package com.github.micycle1.mqrtree;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.PriorityQueue;
import java.util.function.Function;

import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Envelope;

/**
 * An mqr-tree supporting online insertion and removal, for points and
 * rectangles.
 *
 * <h2>The exact tree is a function of its contents</h2>
 * <p>
 * Moreau &amp; Osborn note (section 4) that every object "has only one possible
 * location in the tree", whatever the insertion order. Taken as a definition,
 * for a set of objects S:
 *
 * <pre>
 * tree(S) = the object itself,                          if |S| = 1
 *         = a CENTER node listing S,                    if all of S share a centroid
 *         = a node with children tree(S_NW) ... tree(S_EQ), otherwise
 * </pre>
 *
 * where S_q holds the objects whose <em>own</em> centroid lies in quadrant q of
 * the centre of S's MBR. "Rebalancing" then has an exact meaning: after an
 * update, restore tree(S). A subtree is never placed by the centre of its MBR;
 * for rectangles that centre can lie in a different quadrant from every object
 * in the subtree.
 *
 * <h2>Slack</h2>
 * <p>
 * For objects arriving in random order, an update moves few centres, and by
 * little. But if the MBR grows steadily (say, points sorted by x and y) then the
 * centre at every level keeps drifting, and tree(S) itself differs in a number
 * of places proportional to |S| after each insertion, so no algorithm can
 * maintain it cheaply. Therefore each node remembers the pivot that it was split
 * about, and is only split anew once the centre of its MBR strays from the pivot
 * by more than a given fraction (the slack) of the MBR's width or height. A
 * node must then grow or shrink in proportion to its size between splits. Slack
 * affects only the shape of the tree, not query results. With a slack of 0 the
 * tree is always exactly tree(S).
 *
 * <h2>Termination</h2>
 * <p>
 * Quadrants own their boundaries in a pinwheel (N to NW, E to NE, S to SE, W to
 * SW). The object reaching furthest west has its centroid on or west of the
 * centre line, and likewise for the other three sides; as each pinwheel quadrant
 * strictly excludes one side in each axis, no quadrant can hold all of S. Every
 * child is therefore strictly smaller than its parent. (Giving both N and E to
 * NE breaks this: two rectangles forming a cross would never separate.) The
 * argument needs only that addition is monotonic, so it survives floating-point
 * rounding.
 *
 * <h2>Limitations</h2>
 * <p>
 * The tree is not height-balanced. Depth is logarithmic for typical data, but
 * is linear for input such as many nested rectangles sharing a corner; as
 * operations are recursive, several thousand of these can overflow the stack.
 * Not thread-safe.
 *
 * @param <T> the type of object stored in the tree
 */
public class MQRTree<T> {

	static final int NW = 0, NE = 1, SW = 2, SE = 3, EQ = 4;

	/** An empty tree is null; a tree of one object is a bare Leaf. */
	Entry<T> root;

	static final double DEFAULT_SLACK = 0.1;

	private final double slack;

	/** Creates an empty tree with the default slack (0.1), which suits most uses. */
	public MQRTree() {
		this(DEFAULT_SLACK);
	}

	/**
	 * Creates an empty tree with a given slack: how far the tree may drift out of
	 * shape before it reorganises itself. This trades update speed against query
	 * speed, and never affects query results.
	 *
	 * <p>
	 * A node splits its objects about the centre of their bounding box, which
	 * moves as the box grows. Slack is how far off-centre the split may become, as a
	 * fraction of the box's size, before the node is reorganised. It matters most
	 * when objects arrive in spatial order (say, sorted by x, or along a route), as
	 * then the box grows with nearly every insertion.
	 *
	 * <ul>
	 * <li><b>0.1</b> (default): suits any insertion order.
	 * <li><b>0.2 to 0.3</b>: if objects arrive in spatial order and you insert more
	 * than you query. Insertion is cheaper; queries are slightly slower.
	 * <li><b>0</b>: if the tree's shape must not depend on insertion order, as in
	 * the paper. Avoid for large data arriving in spatial order: each insertion may
	 * then reorganise much of the tree.
	 * </ul>
	 *
	 * @param slack from 0 to less than 0.5
	 */
	public MQRTree(double slack) {
		if (!(slack >= 0 && slack < 0.5)) {
			throw new IllegalArgumentException("Slack must be in [0, 0.5): " + slack);
		}
		this.slack = slack;
	}

	/**
	 * Builds a tree top-down, which is quicker than inserting the items one at a
	 * time. Later updates use the default slack.
	 */
	public static <T> MQRTree<T> build(Collection<? extends T> items, Function<? super T, Envelope> envelope) {
		MQRTree<T> tree = new MQRTree<>();
		tree.insertAll(items, envelope);
		return tree;
	}

	public int size() {
		return root == null ? 0 : root.size();
	}

	public boolean isEmpty() {
		return root == null;
	}

	/**
	 * Inserts an object.
	 *
	 * <p>
	 * Insert objects in whatever order you have them; there is no need to shuffle or
	 * sort. Insertion is slowest when objects keep extending the area covered by the
	 * tree (say, points sorted by x), as the tree must then reorganise itself more
	 * often, and an occasional insertion may take much longer than the rest. Even
	 * so, the tree does not become lopsided, unlike a simple k-d tree. To insert many
	 * objects at once, prefer {@link #insertAll}.
	 *
	 * @throws IllegalArgumentException if the envelope is null (empty) or not finite
	 */
	public void insert(T obj, Envelope env) {
		Leaf<T> leaf = new Leaf<>(obj, env);
		// Descend for as long as pivots can stay put, which is nearly always.
		Node<T> parent = null;
		int slot = -1;
		Entry<T> e = root;
		while (e instanceof Node<T> n && n.bucket == null && isTolerable(n.pivotX, n.pivotY, Math.min(n.minX, leaf.minX), Math.min(n.minY, leaf.minY),
				Math.max(n.maxX, leaf.maxX), Math.max(n.maxY, leaf.maxY))) {
			n.include(leaf);
			parent = n;
			slot = quadrant(leaf.cx, leaf.cy, n.pivotX, n.pivotY);
			e = n.children[slot];
		}
		e = e == null ? leaf : settle(listOf(e, leaf));
		if (parent == null) {
			root = e;
		} else {
			parent.children[slot] = e;
		}
	}

	/**
	 * Inserts many objects at once, reorganising the tree in a single pass. This is
	 * much quicker than inserting them one at a time if they extend the area covered
	 * by the tree, and otherwise about as quick. Their order does not matter.
	 *
	 * @throws IllegalArgumentException if any envelope is null (empty) or not
	 *                                  finite, in which case nothing is inserted
	 */
	public void insertAll(Collection<? extends T> items, Function<? super T, Envelope> envelope) {
		List<Entry<T>> pieces = new ArrayList<>(items.size() + 1);
		for (T item : items) {
			pieces.add(new Leaf<>(item, envelope.apply(item)));
		}
		if (pieces.isEmpty()) {
			return;
		}
		if (root != null) {
			pieces.add(root);
		}
		root = settle(pieces);
	}

	/**
	 * Removes one occurrence of an object.
	 *
	 * @param env the envelope the object was inserted with
	 * @return true if the object was found and removed
	 */
	public boolean remove(T obj, Envelope env) {
		int before = size();
		root = take(root, new Leaf<>(obj, env));
		if (root != null) {
			root = settle(listOf(root));
		}
		return size() < before;
	}

	/** Returns the objects whose envelopes intersect the query envelope. */
	public List<T> search(Envelope query) {
		List<T> results = new ArrayList<>();
		if (root != null && !query.isNull()) {
			search(root, query, results);
		}
		return results;
	}

	/**
	 * Returns the k objects whose envelopes are nearest to the query point, nearest
	 * first (or every object, if there are fewer than k). Ties are broken
	 * arbitrarily.
	 */
	public List<T> knnSearch(Coordinate query, int k) {
		List<T> results = new ArrayList<>();
		if (root == null || k <= 0) {
			return results;
		}
		PriorityQueue<Candidate<T>> queue = new PriorityQueue<>();
		queue.add(new Candidate<>(root, query));
		while (!queue.isEmpty()) {
			Entry<T> e = queue.poll().entry;
			if (e instanceof Leaf<T> leaf) {
				// Everything still queued is at least this far away.
				results.add(leaf.obj);
				if (results.size() == k) {
					break;
				}
			} else {
				Node<T> n = (Node<T>) e;
				if (n.bucket != null) {
					for (Leaf<T> leaf : n.bucket) {
						queue.add(new Candidate<>(leaf, query));
					}
				} else {
					for (Entry<T> child : n.children) {
						if (child != null) {
							queue.add(new Candidate<>(child, query));
						}
					}
				}
			}
		}
		return results;
	}

	private static <T> void search(Entry<T> e, Envelope query, List<T> results) {
		if (!e.intersects(query)) {
			return;
		}
		if (e instanceof Leaf<T> leaf) {
			results.add(leaf.obj);
			return;
		}
		if (e.isWithin(query)) {
			collect(e, results); // no need to test anything inside
			return;
		}
		Node<T> n = (Node<T>) e;
		if (n.bucket != null) {
			for (Leaf<T> leaf : n.bucket) {
				search(leaf, query, results);
			}
		} else {
			for (Entry<T> child : n.children) {
				if (child != null) {
					search(child, query, results);
				}
			}
		}
	}

	/** Adds every object within e to the results. */
	private static <T> void collect(Entry<T> e, List<T> results) {
		if (e instanceof Leaf<T> leaf) {
			results.add(leaf.obj);
			return;
		}
		Node<T> n = (Node<T>) e;
		if (n.bucket != null) {
			for (Leaf<T> leaf : n.bucket) {
				results.add(leaf.obj);
			}
		} else {
			for (Entry<T> child : n.children) {
				if (child != null) {
					collect(child, results);
				}
			}
		}
	}

	/* ========================= Maintaining tree(S) ========================= */

	/*
	 * An update happens in two steps. First, objects are taken out of, or set down
	 * beside, existing subtrees without regard for the resulting shape. Nodes that
	 * lose objects this way are marked dirty; their bounds and size are kept
	 * correct, but their pivots may no longer be central. Then settle()
	 * restores a valid shape, top-down.
	 *
	 * As a node's MBR depends only on which objects it holds, settle() knows its
	 * final pivot at once and visits it only once. Reinserting misplaced objects
	 * one at a time (as in Fig. 9 of the paper) gives the same tree, but each
	 * reinsertion may displace objects in the level below, each of which may do the
	 * same again, so that the work can multiply with every level.
	 */

	/**
	 * Returns a clean tree of all objects within the given entries. Clean subtrees
	 * that remain valid are reused without being visited. This one operation serves for
	 * insertion, removal and bulk loading.
	 *
	 * @param pieces one or more entries, dirty or clean. The entries and the list
	 *               are consumed.
	 */
	private Entry<T> settle(List<Entry<T>> pieces) {
		// Build upon the largest piece, to disturb as little as possible.
		Entry<T> base = pieces.get(0);
		for (Entry<T> e : pieces) {
			if (e.size() > base.size()) {
				base = e;
			}
		}
		if (pieces.size() == 1 && !base.isDirty()) {
			return base;
		}

		Node<T> n = new Node<>();
		for (Entry<T> e : pieces) {
			n.include(e);
		}
		if (n.isConcentric()) {
			n.bucket = base instanceof Node<T> center ? center.bucket : new ArrayList<>();
			for (Entry<T> e : pieces) {
				if (e instanceof Leaf<T> leaf) {
					n.bucket.add(leaf);
				} else if (e != base) {
					n.bucket.addAll(((Node<T>) e).bucket);
				}
			}
			return n;
		}

		n.pivotX = n.cx();
		n.pivotY = n.cy();
		if (base instanceof Node<T> b && b.bucket == null && isTolerable(b.pivotX, b.pivotY, n.minX, n.minY, n.maxX, n.maxY)) {
			n.pivotX = b.pivotX;
			n.pivotY = b.pivotY;
		}
		double cx = n.pivotX, cy = n.pivotY;
		List<Entry<T>> detached = new ArrayList<>();
		if (quadrantOf(base, cx, cy) < 0) {
			// Keep what we can of the base's children; otherwise it moves in one piece.
			n.children = ((Node<T>) base).children;
			for (int q = 0; q < 5; q++) {
				if (n.children[q] != null) {
					n.children[q] = detach(n.children[q], q, cx, cy, detached);
				}
			}
		} else {
			n.children = newArray();
			detached.add(base);
		}

		@SuppressWarnings("unchecked")
		List<Entry<T>>[] parts = new List[5];
		for (Entry<T> e : detached) {
			place(e, cx, cy, parts);
		}
		for (Entry<T> e : pieces) {
			if (e != base) {
				place(e, cx, cy, parts);
			}
		}
		for (int q = 0; q < 5; q++) {
			Entry<T> child = n.children[q];
			if (child != null && (parts[q] != null || child.isDirty())) {
				addTo(parts, q, child);
			}
			if (parts[q] != null) {
				n.children[q] = settle(parts[q]);
			}
		}
		return n;
	}

	/** Whether a pivot is close enough to the centre of an MBR. */
	private boolean isTolerable(double pivotX, double pivotY, double minX, double minY, double maxX, double maxY) {
		// Doubled, as pivots are.
		return Math.abs(minX + maxX - pivotX) <= 2 * slack * (maxX - minX) && Math.abs(minY + maxY - pivotY) <= 2 * slack * (maxY - minY);
	}

	/**
	 * Returns those objects of e in quadrant q of the given pivot (dirty, or null
	 * if there are none), adding the rest to a list as intact subtrees.
	 */
	private static <T> Entry<T> detach(Entry<T> e, int q, double cx, double cy, List<Entry<T>> detached) {
		if (quadrantOf(e, cx, cy) == q) {
			return e;
		}
		if (!reaches(e, q, cx, cy)) {
			detached.add(e);
			return null;
		}
		// The centroids straddle the boundary, so e is a node and is not CENTER.
		Node<T> n = (Node<T>) e;
		for (int i = 0; i < 5; i++) {
			if (n.children[i] != null) {
				n.children[i] = detach(n.children[i], q, cx, cy, detached);
			}
		}
		return loosen(n);
	}

	/** Allots an entry to quadrants, splitting it only where it spans several. */
	private static <T> void place(Entry<T> e, double cx, double cy, List<Entry<T>>[] parts) {
		int q = quadrantOf(e, cx, cy);
		if (q >= 0) {
			addTo(parts, q, e);
		} else {
			for (Entry<T> child : ((Node<T>) e).children) {
				if (child != null) {
					place(child, cx, cy, parts);
				}
			}
		}
	}

	@SafeVarargs
private static <T> List<Entry<T>> listOf(Entry<T>... entries) {
	return new ArrayList<>(Arrays.asList(entries));
}

@SuppressWarnings("unchecked")
private static <T> Entry<T>[] newArray() {
	return new Entry[5];
}

private static <T> void addTo(List<Entry<T>>[] parts, int q, Entry<T> e) {
		if (parts[q] == null) {
			parts[q] = new ArrayList<>(2);
		}
		parts[q].add(e);
	}

	/**
	 * Updates and marks a node whose children have lost objects.
	 *
	 * @return the node, or its only child if one is left, or null if none are
	 */
	private static <T> Entry<T> loosen(Node<T> n) {
		Entry<T> only = null;
		int count = 0;
		for (Entry<T> child : n.children) {
			if (child != null) {
				only = child;
				count++;
			}
		}
		if (count <= 1) {
			return only;
		}
		n.recompute();
		n.dirty = true;
		return n;
	}

	/** Returns e without the leaf's object (dirty), or e itself if not present. */
	private static <T> Entry<T> take(Entry<T> e, Leaf<T> leaf) {
		if (e == null) {
			return null;
		}
		if (e instanceof Leaf<T> other) {
			return other.matches(leaf) ? null : other;
		}
		Node<T> n = (Node<T>) e;
		if (n.bucket != null) {
			for (int i = 0; i < n.bucket.size(); i++) {
				if (n.bucket.get(i).matches(leaf)) {
					n.bucket.remove(i);
					n.recompute();
					return n.bucket.size() == 1 ? n.bucket.get(0) : n;
				}
			}
			return n;
		}
		int q = quadrant(leaf.cx, leaf.cy, n.pivotX, n.pivotY);
		int before = n.children[q] == null ? 0 : n.children[q].size();
		n.children[q] = take(n.children[q], leaf);
		int after = n.children[q] == null ? 0 : n.children[q].size();
		return after < before ? loosen(n) : n;
	}

	/* ============================== Quadrants ============================== */

	/*
	 * Centroids and pivots are held as min + max, i.e. twice the true centroid. Halving would
	 * gain nothing, as they are only ever compared with each other.
	 */

	/** The quadrant of centroid (x, y) relative to pivot (cx, cy). */
	static int quadrant(double x, double y, double cx, double cy) {
		if (x > cx) {
			return y >= cy ? NE : SE;
		}
		if (x < cx) {
			return y <= cy ? SW : NW;
		}
		return y > cy ? NW : y < cy ? SE : EQ;
	}

	/** The quadrant holding every centroid of e, or -1 if they span several. */
	private static int quadrantOf(Entry<?> e, double cx, double cy) {
		int q = quadrant(e.cMinX(), e.cMinY(), cx, cy);
		return q == quadrant(e.cMaxX(), e.cMaxY(), cx, cy) ? q : -1;
	}

	/** Whether the bounds of e's centroids overlap quadrant q. */
	private static boolean reaches(Entry<?> e, int q, double cx, double cy) {
		return switch (q) {
			case NW -> e.cMinX() <= cx && e.cMaxY() > cy;
			case NE -> e.cMaxX() > cx && e.cMaxY() >= cy;
			case SW -> e.cMinX() < cx && e.cMinY() <= cy;
			case SE -> e.cMaxX() >= cx && e.cMinY() < cy;
			default -> e.cMinX() <= cx && e.cMaxX() >= cx && e.cMinY() <= cy && e.cMaxY() >= cy;
		};
	}

	/* ============================== Structure ============================== */

	/** A tree of one or more objects. */
	abstract static class Entry<T> {
		/** MBR. */
		double minX, minY, maxX, maxY;

		abstract int size();

		/** Whether this must be settled before use; see settle(). */
		boolean isDirty() {
			return false;
		}

		/* Bounds of the centroids of the objects within. */

		abstract double cMinX();

		abstract double cMinY();

		abstract double cMaxX();

		abstract double cMaxY();

		/** Centre of the MBR. */
		final double cx() {
			return minX + maxX;
		}

		final double cy() {
			return minY + maxY;
		}

		/** Whether all objects within share a centroid. */
		final boolean isConcentric() {
			return cMinX() == cMaxX() && cMinY() == cMaxY();
		}

		final boolean intersects(Envelope env) {
			return minX <= env.getMaxX() && maxX >= env.getMinX() && minY <= env.getMaxY() && maxY >= env.getMinY();
		}

		final boolean isWithin(Envelope env) {
			return minX >= env.getMinX() && maxX <= env.getMaxX() && minY >= env.getMinY() && maxY <= env.getMaxY();
		}
	}

	/** A single object. */
	static final class Leaf<T> extends Entry<T> {
		final T obj;
		final double cx, cy;

		Leaf(T obj, Envelope env) {
			this.obj = obj;
			minX = env.getMinX();
			minY = env.getMinY();
			maxX = env.getMaxX();
			maxY = env.getMaxY();
			cx = minX + maxX;
			cy = minY + maxY;
			if (env.isNull() || !Double.isFinite(cx) || !Double.isFinite(cy)) {
				throw new IllegalArgumentException("Envelope must be non-null and finite: " + env);
			}
		}

		boolean matches(Leaf<T> o) {
			return minX == o.minX && minY == o.minY && maxX == o.maxX && maxY == o.maxY && (obj == null ? o.obj == null : obj.equals(o.obj));
		}

		@Override
		int size() {
			return 1;
		}

		@Override
		double cMinX() {
			return cx;
		}

		@Override
		double cMinY() {
			return cy;
		}

		@Override
		double cMaxX() {
			return cx;
		}

		@Override
		double cMaxY() {
			return cy;
		}
	}

	/** Two or more objects: either a NORMAL node or a CENTER node. */
	static final class Node<T> extends Entry<T> {
		/** Children by quadrant, at least two non-null. Null for a CENTER node. */
		Entry<T>[] children;
		/** Objects sharing a centroid. Null for a NORMAL node. */
		List<Leaf<T>> bucket;
		/** The point dividing the quadrants of a NORMAL node (doubled). */
		double pivotX, pivotY;
		private double cMinX, cMinY, cMaxX, cMaxY;
		private int size;
		private boolean dirty;

		Node() {
			clear();
		}

		private void clear() {
			minX = minY = cMinX = cMinY = Double.POSITIVE_INFINITY;
			maxX = maxY = cMaxX = cMaxY = Double.NEGATIVE_INFINITY;
			size = 0;
		}

		/** Extends the bounds and size (but not the children) to cover an entry. */
		void include(Entry<T> e) {
			minX = Math.min(minX, e.minX);
			minY = Math.min(minY, e.minY);
			maxX = Math.max(maxX, e.maxX);
			maxY = Math.max(maxY, e.maxY);
			cMinX = Math.min(cMinX, e.cMinX());
			cMinY = Math.min(cMinY, e.cMinY());
			cMaxX = Math.max(cMaxX, e.cMaxX());
			cMaxY = Math.max(cMaxY, e.cMaxY());
			size += e.size();
		}

		void recompute() {
			clear();
			for (Entry<T> e : bucket != null ? bucket : Arrays.asList(children)) {
				if (e != null) {
					include(e);
				}
			}
		}

		@Override
		int size() {
			return size;
		}

		@Override
		boolean isDirty() {
			return dirty;
		}

		@Override
		double cMinX() {
			return cMinX;
		}

		@Override
		double cMinY() {
			return cMinY;
		}

		@Override
		double cMaxX() {
			return cMaxX;
		}

		@Override
		double cMaxY() {
			return cMaxY;
		}
	}

	private static final class Candidate<T> implements Comparable<Candidate<T>> {
		final Entry<T> entry;
		final double distSq;

		Candidate(Entry<T> e, Coordinate p) {
			entry = e;
			double dx = Math.max(0, Math.max(e.minX - p.x, p.x - e.maxX));
			double dy = Math.max(0, Math.max(e.minY - p.y, p.y - e.maxY));
			distSq = dx * dx + dy * dy;
		}

		@Override
		public int compareTo(Candidate<T> o) {
			return Double.compare(distSq, o.distSq);
		}
	}
}
