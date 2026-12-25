package com.github.micycle1.mqrtree;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.ConcurrentModificationException;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;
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
 * tree(S) = a bucket listing S,                              if |S| &lt;= capacity, or all of S share a centroid
 *         = a node with children tree(S_NW) ... tree(S_EQ),  otherwise
 * </pre>
 *
 * where S_q holds the objects whose <em>own</em> centroid lies in quadrant q of
 * a pivot, which depends only on S (see {@link Split}). "Rebalancing" then has an
 * exact meaning: after an update, restore tree(S). A subtree is never placed by
 * the centre of its MBR; for rectangles that centre can lie in a different
 * quadrant from every object in the subtree. The tree of the paper is that with a
 * capacity of 1 and {@link Split#MBR}.
 *
 * <h2>Slack</h2>
 * <p>
 * For objects arriving in random order, an update moves few pivots, and by
 * little. But if the MBR grows steadily (say, points sorted by x and y) then the
 * centre at every level keeps drifting, and tree(S) itself differs in a number
 * of places proportional to |S| after each insertion, so no algorithm can
 * maintain it cheaply. Therefore each node keeps the pivot that it was split
 * about until two things are true, given some fraction (the slack): the ideal
 * pivot has strayed by more than that fraction of the node's width or height, and
 * the objects added or removed since amount to that fraction of its size. The first
 * spares nodes that merely grow. The second bounds the cost: splitting a node anew
 * is paid for by a proportional number of updates, even if single objects far from
 * the rest come and go. Slack affects only the shape of the tree, not query
 * results. With a slack of 0 the tree is always exactly tree(S).
 *
 * <h2>Termination</h2>
 * <p>
 * Quadrants own their boundaries in a pinwheel (N to NW, E to NE, S to SE, W to
 * SW), so each quadrant strictly excludes one side in each axis. Hence no
 * quadrant can hold all of S if the pivot is within the bounds of the centroids
 * of S, edges included, as then there is a centroid on or beyond the pivot on
 * every side. (Giving both N and E to NE breaks this: two rectangles forming a
 * cross would never separate.) The centre of the MBR is always within those
 * bounds: the object reaching furthest west has its centroid on or west of it,
 * and likewise for the other sides. This needs only that addition is monotonic,
 * so it survives floating-point rounding.
 *
 * <h2>Limitations</h2>
 * <p>
 * The tree is not height-balanced. Depth is logarithmic for typical data, but with
 * {@link Split#MBR} it is linear for many nested rectangles sharing a corner. As
 * operations are recursive, a depth of several thousand can overflow the stack.
 * With the other splits only contrived data comes near that: centroids spaced
 * exponentially, over hundreds of orders of magnitude. Distances are compared as
 * squares, so those beyond about 1e154, or below 1e-162, count as equal. Not
 * thread-safe.
 *
 * @param <T> the type of object stored in the tree
 */
public class MQRTree<T> {

	/** Where a node divides its objects into quadrants. For points all are the same. */
	public enum Split {
		/**
		 * The centre of the objects' MBR, as in the paper. It tends to set large objects
		 * apart from small ones, which suits queries. But a few very large objects may
		 * draw it to a corner, where it separates little: the tree is then deep, and for
		 * nested rectangles sharing a corner the depth is linear, so that several thousand
		 * can overflow the stack.
		 */
		MBR,
		/**
		 * The centre of the bounds of the objects' centroids. The sizes of objects have
		 * no influence, and depth is least, but large and small objects are mixed.
		 */
		CENTROIDS,
		/** As MBR, unless that is near a corner of the centroids' bounds; then as CENTROIDS. */
		ADAPTIVE
	}

	static final int NW = 0, NE = 1, SW = 2, SE = 3, EQ = 4;

	static final double DEFAULT_SLACK = 0.1;

	static final int DEFAULT_CAPACITY = 16;

	/** How far within the centroids' bounds (as a fraction) a pivot must be, along either axis, not to be near a corner. */
	static final double MARGIN = 0.1;

	/** Null if the tree is empty. */
	Entry root;

	private final double slack;

	private final int capacity;

	private final Split split;

	/** Counts updates, for the benefit of iterators. */
	private int modCount;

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
	 * A node splits its objects about a central point, which moves as the area they
	 * cover grows. Slack is how far off-centre the split may become, as a fraction of
	 * the size of that area, before the node is reorganised (which also waits until that
	 * fraction of its objects has changed). It matters most when
	 * objects arrive in spatial order (say, sorted by x, or along a route), as then
	 * the area grows with nearly every insertion.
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
		this(slack, DEFAULT_CAPACITY, Split.ADAPTIVE);
	}

	/**
	 * Creates an empty tree with full control of its structure, none of which affects
	 * query results. {@code new MQRTree<>(0, 1, Split.MBR)} gives the tree of the
	 * paper.
	 *
	 * @param slack    see {@link #MQRTree(double)}
	 * @param capacity how many objects may share a leaf, whatever their positions. A
	 *                 larger capacity saves memory and favours updates and large
	 *                 range searches; a smaller one favours searches for few objects.
	 * @param split    where to split nodes
	 */
	public MQRTree(double slack, int capacity, Split split) {
		if (!(slack >= 0 && slack < 0.5)) {
			throw new IllegalArgumentException("Slack must be in [0, 0.5): " + slack);
		}
		if (capacity < 1) {
			throw new IllegalArgumentException("Capacity must be at least 1: " + capacity);
		}
		this.slack = slack;
		this.capacity = capacity;
		this.split = Objects.requireNonNull(split);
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
		return root == null ? 0 : root.size;
	}

	public boolean isEmpty() {
		return root == null;
	}

	/* =============================== Updates =============================== */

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
		Bucket added = new Bucket(1);
		added.add(obj, env);
		root = add(root, added, 0, 1);
		modCount++;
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
		Bucket added = new Bucket(items.size());
		for (T item : items) {
			added.add(item, envelope.apply(item));
		}
		if (added.size > 0) {
			root = add(root, added, 0, added.size);
			modCount++;
		}
	}

	/**
	 * Removes one occurrence of an object.
	 *
	 * @param env the envelope the object was inserted with
	 * @return true if the object was found and removed
	 */
	public boolean remove(T obj, Envelope env) {
		Bucket removed = new Bucket(1);
		removed.add(obj, env);
		int before = size();
		if (before == 0) {
			return false;
		}
		root = take(root, removed);
		if (size() == before) {
			return false;
		}
		modCount++;
		return true;
	}

	/**
	 * Adds objects lo to hi of a (which it reorders) to a tree.
	 *
	 * @param top the tree, which is consumed; may be null
	 * @return the resulting tree
	 */
	private Entry add(Entry top, Bucket a, int lo, int hi) {
		if (lo == hi) {
			return top;
		}
		// Descend without recursion for as long as the objects keep together, as a single one does.
		Node parent = null;
		int slot = -1;
		Entry e = top;
		while (e instanceof Node n) {
			n.include(a, lo, hi);
			n.updates += hi - lo;
			if (!isTolerable(n) && !recentre(n)) {
				break;
			}
			if (hi - lo > 1) {
				distribute(n, a, lo, hi);
				return top;
			}
			parent = n;
			slot = quadrant(a.cx(lo), a.cy(lo), n.pivotX, n.pivotY);
			e = n.children[slot];
		}
		e = e instanceof Node n ? split(n, a, lo, hi) : e instanceof Bucket b ? add(b, a, lo, hi) : build(a, lo, hi);
		if (parent == null) {
			return e;
		}
		parent.children[slot] = e;
		return top;
	}

	/** The same for a tree that is a bucket. */
	private Entry add(Bucket b, Bucket a, int lo, int hi) {
		if (b.size + (hi - lo) <= capacity || isConcentric(b, a, lo, hi)) {
			b.addAll(a, lo, hi);
			return b;
		}
		if (b.size > capacity) {
			// All of b shares a centroid, so it stays in one piece, however large.
			Node n = new Node();
			n.includeLeaf(b, capacity);
			n.include(a, lo, hi);
			choosePivot(n);
			n.children[quadrantOf(b, n.pivotX, n.pivotY)] = b;
			distribute(n, a, lo, hi);
			return n;
		}
		Bucket all = new Bucket(b.size + (hi - lo));
		all.copy(b, 0, b.size);
		all.copy(a, lo, hi);
		return build(all, 0, all.size);
	}

	/** Adds objects lo to hi of a to the children of n, whose bounds already cover them. */
	private void distribute(Node n, Bucket a, int lo, int hi) {
		int[] ends = a.partition(lo, hi, n.pivotX, n.pivotY);
		for (int q = 0, start = lo; q < 5; start = ends[q++]) {
			n.children[q] = add(n.children[q], a, start, ends[q]);
		}
	}

	/**
	 * Splits a node about a new pivot. In each quadrant, the largest child to remain in
	 * one piece is reused; the objects of all others are handed out anew.
	 *
	 * @param n a node whose bounds and size, but not children, include objects lo to
	 *          hi of a
	 */
	private Entry split(Node n, Bucket a, int lo, int hi) {
		Node fresh = new Node();
		fresh.include(n);
		choosePivot(fresh);
		Entry[] kept = fresh.children;
		int all = quadrantOfAll(n.children, fresh.pivotX, fresh.pivotY);
		if (all >= 0) {
			// The new objects are so far away that n moves down as it is.
			n.recompute(capacity);
			n.updates -= hi - lo;
			kept[all] = n;
			distribute(fresh, a, lo, hi);
			return fresh;
		}

		// Of the children in each quadrant, keep the largest.
		for (Entry child : n.children) {
			int q = child == null ? -1 : quadrantOf(child, fresh.pivotX, fresh.pivotY);
			if (q >= 0 && (kept[q] == null || child.size > kept[q].size)) {
				kept[q] = child;
			}
		}
		int count = n.size;
		for (Entry child : kept) {
			count -= child == null ? 0 : child.size;
		}
		Bucket loose = new Bucket(count);
		for (Entry child : n.children) {
			if (!Arrays.asList(kept).contains(child)) {
				gather(child, loose);
			}
		}
		if (lo < hi) {
			loose.copy(a, lo, hi);
		}
		distribute(fresh, loose, 0, count);
		return fresh;
	}

	/**
	 * Takes an object out of a tree.
	 *
	 * @param e the tree, which is consumed
	 * @return the resulting tree, or null if it is empty
	 */
	private Entry take(Entry e, Bucket removed) {
		if (e instanceof Bucket b) {
			b.remove(removed);
			return b.size == 0 ? null : b;
		}
		Node n = (Node) e;
		int q = quadrant(removed.cx(0), removed.cy(0), n.pivotX, n.pivotY);
		if (n.children[q] == null) {
			return n;
		}
		int before = n.children[q].size;
		Entry child = n.children[q] = take(n.children[q], removed);
		if (child != null && child.size == before) {
			return n; // not found
		}
		n.updates++;
		if (n.isBoundedBy(removed)) {
			n.recompute(capacity);
		} else {
			n.size--;
		}

		Entry only = child == null ? n.onlyChild() : null;
		if (only != null) {
			return only;
		}
		if (n.size <= capacity || n.isConcentric()) {
			Bucket all = new Bucket(n.size);
			gather(n, all);
			return build(all, 0, all.size);
		}
		return isTolerable(n) || recentre(n) ? n : split(n, null, 0, 0);
	}

	/** Copies all objects of e (which may be null) to a bucket, given room. */
	private static void gather(Entry e, Bucket to) {
		if (e instanceof Bucket b) {
			to.copy(b, 0, b.size);
		} else if (e != null) {
			for (Entry child : ((Node) e).children) {
				gather(child, to);
			}
		}
	}

	/** Returns tree(S) for objects lo to hi of a, which it reorders. */
	private Entry build(Bucket a, int lo, int hi) {
		if (lo == hi) {
			return null;
		}
		if (hi - lo <= capacity) {
			return a.range(lo, hi);
		}
		Node n = new Node();
		n.include(a, lo, hi);
		if (n.isConcentric()) {
			return a.range(lo, hi);
		}
		choosePivot(n);
		int[] ends = a.partition(lo, hi, n.pivotX, n.pivotY);
		for (int q = 0, start = lo; q < 5; start = ends[q++]) {
			n.children[q] = build(a, start, ends[q]);
		}
		return n;
	}

	/* =============================== Pivots ================================ */

	/*
	 * Centroids and pivots are held as min + max, i.e. twice the true centroid. Halving would
	 * gain nothing, as they are only ever compared with each other.
	 */

	/** Whether MBR centres are in use for a node with these bounds, rather than centres of the centroids' bounds. */
	private boolean usesMbr(Node n) {
		return split == Split.MBR || split == Split.ADAPTIVE && n.isCentral(n.cx(), n.cy(), MARGIN);
	}

	/** Sets the pivot of tree(S), given the bounds of S. */
	private void choosePivot(Node n) {
		boolean mbr = usesMbr(n);
		n.pivotX = mbr ? n.cx() : middle(n.cMinX, n.cMaxX);
		n.pivotY = mbr ? n.cy() : middle(n.cMinY, n.cMaxY);
		n.updates = 0;
	}

	/** Whether a node may keep its pivot, though choosePivot() might set another. */
	private boolean isTolerable(Node n) {
		double x = n.pivotX, y = n.pivotY;
		if (!(x >= n.cMinX && x <= n.cMaxX && y >= n.cMinY && y <= n.cMaxY)) {
			return false; // might not separate anything
		}
		if (n.updates < slack * n.size) {
			return true; // too soon: a few objects may move the centre far, but most are still well split
		}
		return usesMbr(n) ? isNear(x, n.cx(), 2 * slack * (n.maxX - n.minX)) && isNear(y, n.cy(), 2 * slack * (n.maxY - n.minY))
				: isNear(x, middle(n.cMinX, n.cMaxX), slack * (n.cMaxX - n.cMinX)) && isNear(y, middle(n.cMinY, n.cMaxY), slack * (n.cMaxY - n.cMinY));
	}

	private static boolean isNear(double a, double b, double tolerance) {
		return a == b || Math.abs(a - b) <= tolerance;
	}

	/** Moves a node's pivot to where it should be, if that leaves every child in its quadrant. */
	private boolean recentre(Node n) {
		double oldX = n.pivotX, oldY = n.pivotY;
		int updates = n.updates;
		choosePivot(n);
		for (int q = 0; q < 5; q++) {
			if (n.children[q] != null && quadrantOf(n.children[q], n.pivotX, n.pivotY) != q) {
				n.pivotX = oldX;
				n.pivotY = oldY;
				n.updates = updates;
				return false;
			}
		}
		return true;
	}

	/** The middle of a range; never outside it, whatever the rounding. */
	private static double middle(double min, double max) {
		double middle = (min + max) / 2;
		return Double.isFinite(middle) ? middle : min / 2 + max / 2;
	}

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
	private int quadrantOf(Entry e, double cx, double cy) {
		if (e instanceof Node n) {
			int q = quadrant(n.cMinX, n.cMinY, cx, cy);
			return q == quadrant(n.cMaxX, n.cMaxY, cx, cy) ? q : -1;
		}
		Bucket b = (Bucket) e;
		int q = quadrant(b.cx(0), b.cy(0), cx, cy);
		for (int i = 1; i < b.distinct(capacity); i++) {
			if (quadrant(b.cx(i), b.cy(i), cx, cy) != q) {
				return -1;
			}
		}
		return q;
	}

	/** The quadrant holding every centroid of the entries (some may be null), or -1 if they span several. */
	private int quadrantOfAll(Entry[] entries, double cx, double cy) {
		int all = -1;
		for (Entry e : entries) {
			if (e != null) {
				int q = quadrantOf(e, cx, cy);
				if (q < 0 || all >= 0 && q != all) {
					return -1;
				}
				all = q;
			}
		}
		return all;
	}

	/** Whether the objects of b and objects lo to hi of a all share a centroid. */
	private boolean isConcentric(Bucket b, Bucket a, int lo, int hi) {
		double x = b.cx(0), y = b.cy(0);
		for (int i = lo; i < hi; i++) {
			if (a.cx(i) != x || a.cy(i) != y) {
				return false;
			}
		}
		for (int i = 1; i < b.distinct(capacity); i++) {
			if (b.cx(i) != x || b.cy(i) != y) {
				return false;
			}
		}
		return true;
	}

	/* =============================== Queries =============================== */

	/** Returns the objects whose envelopes intersect the query envelope. */
	public List<T> search(Envelope query) {
		List<T> results = new ArrayList<>();
		if (root != null && !query.isNull()) {
			search(root, query, results);
		}
		return results;
	}

	private static <T> void search(Entry e, Envelope query, List<T> results) {
		if (!intersects(e.minX, e.minY, e.maxX, e.maxY, query)) {
			return;
		}
		if (e instanceof Bucket b) {
			double[] c = b.coords;
			for (int i = 0, j = 0; i < b.size; i++, j += 4) {
				if (intersects(c[j], c[j + 1], c[j + 2], c[j + 3], query)) {
					results.add(b.item(i));
				}
			}
			return;
		}
		Node n = (Node) e;
		if (n.hasCentroidsWithin(query)) {
			collect(n, results); // no need to test anything inside
			return;
		}
		for (Entry child : n.children) {
			if (child != null) {
				search(child, query, results);
			}
		}
	}

	/** Adds every object within e to the results. */
	private static <T> void collect(Entry e, List<T> results) {
		if (e instanceof Bucket b) {
			for (int i = 0; i < b.size; i++) {
				results.add(b.item(i));
			}
		} else if (e != null) {
			for (Entry child : ((Node) e).children) {
				collect(child, results);
			}
		}
	}

	private static boolean intersects(double minX, double minY, double maxX, double maxY, Envelope env) {
		return minX <= env.getMaxX() && maxX >= env.getMinX() && minY <= env.getMaxY() && maxY >= env.getMinY();
	}

	/**
	 * Returns the k objects whose envelopes are nearest to the query point, nearest
	 * first (or every object, if there are fewer than k). Ties are broken
	 * arbitrarily.
	 */
	public List<T> knnSearch(Coordinate query, int k) {
		if (root == null || k <= 0) {
			return new ArrayList<>();
		}
		Nearest nearest = new Nearest(query, Math.min(k, size()));
		nearest.visit(root);
		return nearest.toList();
	}

	/**
	 * Iterates over all objects by the distance of their envelopes from the query
	 * point, nearest first. This suits searches whose extent is not known beforehand,
	 * such as for the nearest object that meets some condition: only as much of the
	 * tree is visited as the objects taken require. If the number of objects is known,
	 * {@link #knnSearch} is quicker. Ties are broken arbitrarily.
	 *
	 * <p>
	 * If the tree is modified, {@code next()} throws a
	 * {@link ConcurrentModificationException} from then on.
	 */
	public Iterator<T> nearest(Coordinate query) {
		return new NearestIterator(query, null);
	}

	/**
	 * Returns the k objects nearest to the query point according to a distance
	 * function, nearest first (or every object, if there are fewer than k). Ties are
	 * broken arbitrarily.
	 *
	 * @param distance must never be less than the distance to the object's envelope;
	 *                 see {@link DistanceToItem}
	 */
	public List<T> knnSearch(Coordinate query, int k, DistanceToItem<? super T> distance) {
		// Best-first, unlike the search by envelope, as that calls the function least.
		Iterator<T> nearest = nearest(query, distance);
		List<T> results = new ArrayList<>(Math.max(0, Math.min(k, size())));
		while (results.size() < k && nearest.hasNext()) {
			results.add(nearest.next());
		}
		return results;
	}

	/**
	 * Iterates over all objects by their distance from the query point according to a
	 * distance function, nearest first. The function is called at most once for each
	 * object, and only for those whose envelopes are near enough that they might be
	 * next. Otherwise this is as {@link #nearest(Coordinate)}.
	 *
	 * @param distance must never be less than the distance to the object's envelope;
	 *                 see {@link DistanceToItem}
	 */
	public Iterator<T> nearest(Coordinate query, DistanceToItem<? super T> distance) {
		return new NearestIterator(query, Objects.requireNonNull(distance));
	}

	/**
	 * Returns the objects within a distance (inclusive) of the query point, according
	 * to a distance function, in no particular order. There are none if the distance
	 * is negative or NaN. The function is called at most once for each object, and
	 * only for those whose envelopes are within the distance.
	 *
	 * @param distance must never be less than the distance to the object's envelope;
	 *                 see {@link DistanceToItem}
	 */
	public List<T> rangeQuery(Coordinate query, double maxDistance, DistanceToItem<? super T> distance) {
		Objects.requireNonNull(distance);
		List<T> results = new ArrayList<>();
		if (root != null && maxDistance >= 0) {
			// Slightly generous, lest rounding rule out an object at exactly maxDistance.
			double limit = maxDistance * maxDistance * (1 + 1e-14);
			rangeQuery(root, query, maxDistance, limit, distance, results);
		}
		return results;
	}

	/** @param limit the squared distance beyond which envelopes are ruled out */
	private static <T> void rangeQuery(Entry e, Coordinate p, double maxDistance, double limit, DistanceToItem<? super T> distance, List<T> results) {
		if (distanceSquared(e.minX, e.minY, e.maxX, e.maxY, p.x, p.y) > limit) {
			return;
		}
		if (e instanceof Bucket b) {
			double[] c = b.coords;
			for (int i = 0, j = 0; i < b.size; i++, j += 4) {
				if (distanceSquared(c[j], c[j + 1], c[j + 2], c[j + 3], p.x, p.y) <= limit) {
					T item = b.item(i);
					if (distance.distance(p, item) <= maxDistance) {
						results.add(item);
					}
				}
			}
			return;
		}
		for (Entry child : ((Node) e).children) {
			if (child != null) {
				rangeQuery(child, p, maxDistance, limit, distance, results);
			}
		}
	}

	/**
	 * Computes the distance between a query point and an object in the tree, such as
	 * the exact distance to a geometry rather than to its envelope:
	 *
	 * <pre>
	 * MQRTree&lt;LineSegment&gt; tree = ...
	 * tree.knnSearch(query, 5, (q, segment) -&gt; segment.distance(q));
	 * </pre>
	 *
	 * @param <T> the type of object
	 */
	@FunctionalInterface
	public interface DistanceToItem<T> {
		/**
		 * Returns the distance (not squared) from q to the item. It must not be negative
		 * or NaN, nor less than the Euclidean distance from q to the envelope that the
		 * item was inserted with, as objects are ruled out by their envelopes. If it is
		 * less, nearer objects may be missed. Any distance to something within the
		 * envelope qualifies if it is Euclidean, or greater, such as Manhattan.
		 */
		double distance(Coordinate q, T item);
	}

	private static double distanceSquared(double minX, double minY, double maxX, double maxY, double x, double y) {
		double dx = Math.max(0, Math.max(minX - x, x - maxX));
		double dy = Math.max(0, Math.max(minY - y, y - maxY));
		return dx * dx + dy * dy;
	}

	/** Collects the nearest k objects, visiting the tree depth-first. */
	private static final class Nearest {
		/** For each quadrant that a point may be in, the order in which to visit all of them. */
		private static final int[][] ORDER = { { NW, EQ, NE, SW, SE }, { NE, EQ, NW, SE, SW }, { SW, EQ, NW, SE, NE }, { SE, EQ, NE, SW, NW },
				{ EQ, NW, NE, SW, SE } };

		private final double x, y;
		private final int k;
		/** The nearest objects so far, furthest first: keys are negated distances. */
		private final Heap best;
		/** The distance that others must beat: that of the furthest of k objects, or NaN if there are fewer. */
		private double limit = Double.NaN;

		Nearest(Coordinate p, int k) {
			x = p.x;
			y = p.y;
			this.k = k;
			best = new Heap(k);
		}

		void visit(Entry e) {
			if (distanceSquared(e.minX, e.minY, e.maxX, e.maxY, x, y) >= limit) {
				return;
			}
			if (e instanceof Bucket b) {
				double[] c = b.coords;
				for (int i = 0, j = 0; i < b.size; i++, j += 4) {
					double d = distanceSquared(c[j], c[j + 1], c[j + 2], c[j + 3], x, y);
					if (!(d >= limit)) {
						offer(d, b.items[i]);
					}
				}
				return;
			}
			Node n = (Node) e;
			for (int q : ORDER[quadrant(2 * x, 2 * y, n.pivotX, n.pivotY)]) {
				if (n.children[q] != null) {
					visit(n.children[q]);
				}
			}
		}

		private void offer(double distance, Object item) {
			if (best.size < k) {
				best.add(-distance, item);
			} else {
				best.replaceLeast(-distance, item);
			}
			if (best.size == k) {
				limit = -best.keys[0];
			}
		}

		@SuppressWarnings("unchecked")
		<T> List<T> toList() {
			Object[] items = new Object[best.size];
			for (int i = items.length; --i >= 0;) {
				items[i] = best.poll();
			}
			return (List<T>) new ArrayList<>(Arrays.asList(items));
		}
	}

	/** Always opens the nearest entry, putting what it holds in its place. */
	private final class NearestIterator implements Iterator<T> {
		private final double x, y;
		private final int expectedModCount = modCount;
		/** Entries and objects, by envelope. As no entry is empty, objects remain for as long as this holds anything. */
		private final Heap queue = new Heap(64);
		/** The point to give to the distance function: a copy, as the caller may reuse theirs. */
		private final Coordinate query;
		/** Null to go by envelope alone. */
		private final DistanceToItem<? super T> distance;
		/** Objects taken from the queue, by the distance function. Unused if there is none. */
		private final Heap measured;

		NearestIterator(Coordinate p, DistanceToItem<? super T> distance) {
			x = p.x;
			y = p.y;
			this.distance = distance;
			query = distance == null ? null : p.copy();
			measured = distance == null ? null : new Heap(16);
			if (root != null) {
				queue.add(0, root);
			}
		}

		@Override
		public boolean hasNext() {
			return queue.size > 0 || measured != null && measured.size > 0;
		}

		@Override
		@SuppressWarnings("unchecked")
		public T next() {
			if (modCount != expectedModCount) {
				throw new ConcurrentModificationException();
			}
			if (!hasNext()) {
				throw new NoSuchElementException();
			}
			if (distance == null) {
				return pollQueue();
			}
			// Measure objects until none left in the queue can be nearer than the nearest of them.
			while (queue.size > 0 && (measured.size == 0 || queue.keys[0] < measured.keys[0])) {
				if (queue.values[0] instanceof Entry) {
					open((Entry) queue.poll());
				} else {
					T item = (T) queue.poll();
					double d = distance.distance(query, item);
					measured.add(d * d, item);
				}
			}
			return (T) measured.poll();
		}

		/** Returns the object with the nearest envelope. */
		@SuppressWarnings("unchecked")
		private T pollQueue() {
			Object nearest;
			while ((nearest = queue.poll()) instanceof Entry) {
				open((Entry) nearest);
			}
			return (T) nearest; // everything still queued is at least this far away
		}

		/** Queues what an entry holds. */
		private void open(Entry e) {
			if (e instanceof Bucket b) {
				double[] c = b.coords;
				for (int i = 0, j = 0; i < b.size; i++, j += 4) {
					queue.add(distanceSquared(c[j], c[j + 1], c[j + 2], c[j + 3], x, y), b.items[i]);
				}
			} else {
				for (Entry child : ((Node) e).children) {
					if (child != null) {
						queue.add(distanceSquared(child.minX, child.minY, child.maxX, child.maxY, x, y), child);
					}
				}
			}
		}
	}

	/** A binary heap, least key first. */
	private static final class Heap {
		double[] keys;
		Object[] values;
		int size;

		Heap(int length) {
			keys = new double[length];
			values = new Object[length];
		}

		void add(double key, Object value) {
			if (size == keys.length) {
				keys = Arrays.copyOf(keys, 2 * size);
				values = Arrays.copyOf(values, 2 * size);
			}
			int i = size++;
			for (int parent; i > 0 && key < keys[parent = (i - 1) / 2]; i = parent) {
				keys[i] = keys[parent];
				values[i] = values[parent];
			}
			keys[i] = key;
			values[i] = value;
		}

		/** Removes and returns the value with the least key. */
		Object poll() {
			Object least = values[0];
			double key = keys[--size];
			Object value = values[size];
			values[size] = null;
			if (size > 0) {
				replaceLeast(key, value);
			}
			return least;
		}

		/** Puts a value in place of that with the least key. */
		void replaceLeast(double key, Object value) {
			int i = 0;
			for (int child; (child = 2 * i + 1) < size; i = child) {
				if (child + 1 < size && keys[child + 1] < keys[child]) {
					child++;
				}
				if (!(keys[child] < key)) {
					break;
				}
				keys[i] = keys[child];
				values[i] = values[child];
			}
			keys[i] = key;
			values[i] = value;
		}
	}

	/* ============================== Structure ============================== */

	/** A tree of one or more objects. */
	abstract static class Entry {
		/** MBR. */
		double minX, minY, maxX, maxY;

		int size;

		Entry() {
			clear();
		}

		void clear() {
			minX = minY = Double.POSITIVE_INFINITY;
			maxX = maxY = Double.NEGATIVE_INFINITY;
		}

		final void extend(double minX, double minY, double maxX, double maxY) {
			this.minX = Math.min(this.minX, minX);
			this.minY = Math.min(this.minY, minY);
			this.maxX = Math.max(this.maxX, maxX);
			this.maxY = Math.max(this.maxY, maxY);
		}
	}

	/**
	 * A leaf: up to the tree's capacity of any objects, or any number that share a
	 * centroid. The objects' envelopes are packed into one array, for the sake of
	 * memory and locality. Buckets also serve as plain lists of objects during updates.
	 */
	static final class Bucket extends Entry {
		/** Up to this length, arrays are no longer than they need be. */
		private static final int SMALL = 32;

		/** minX, minY, maxX, maxY of each object in turn. */
		double[] coords;
		Object[] items;

		Bucket(int length) {
			coords = new double[4 * length];
			items = new Object[length];
		}

		double cx(int i) {
			return coords[4 * i] + coords[4 * i + 2];
		}

		double cy(int i) {
			return coords[4 * i + 1] + coords[4 * i + 3];
		}

		@SuppressWarnings("unchecked")
		<T> T item(int i) {
			return (T) items[i];
		}

		/** How many objects to look at to see every centroid: a bucket over capacity has only one. */
		int distinct(int capacity) {
			return size > capacity ? 1 : size;
		}

		/** Adds an object, but does not extend the bounds. */
		void add(Object item, Envelope env) {
			reserve(1);
			int j = 4 * size;
			coords[j] = env.getMinX();
			coords[j + 1] = env.getMinY();
			coords[j + 2] = env.getMaxX();
			coords[j + 3] = env.getMaxY();
			if (env.isNull() || !Double.isFinite(cx(size)) || !Double.isFinite(cy(size))) {
				throw new IllegalArgumentException("Envelope must be non-null and finite: " + env);
			}
			items[size++] = item;
		}

		/** Adds objects lo to hi of another bucket. */
		void addAll(Bucket other, int lo, int hi) {
			reserve(hi - lo);
			copy(other, lo, hi);
			extend(size - (hi - lo));
		}

		/** Copies objects lo to hi of another bucket, given room, but does not extend the bounds. */
		void copy(Bucket other, int lo, int hi) {
			System.arraycopy(other.coords, 4 * lo, coords, 4 * size, 4 * (hi - lo));
			System.arraycopy(other.items, lo, items, size, hi - lo);
			size += hi - lo;
		}

		/** Returns a new bucket of objects lo to hi. */
		Bucket range(int lo, int hi) {
			Bucket b = new Bucket(hi - lo);
			b.copy(this, lo, hi);
			b.extend(0);
			return b;
		}

		/** Extends the bounds to cover all objects from the given one on. */
		private void extend(int from) {
			for (int j = 4 * from; j < 4 * size; j += 4) {
				extend(coords[j], coords[j + 1], coords[j + 2], coords[j + 3]);
			}
		}

		private void reserve(int additional) {
			int needed = size + additional;
			if (needed > items.length) {
				resize(needed <= SMALL ? needed : Math.max(needed, size + size / 2));
			}
		}

		private void resize(int length) {
			coords = Arrays.copyOf(coords, 4 * length);
			items = Arrays.copyOf(items, length);
		}

		/** Removes an object equal to that in another bucket, if there is one. */
		void remove(Bucket single) {
			double[] c = single.coords;
			for (int i = 0, j = 0; i < size; i++, j += 4) {
				if (coords[j] == c[0] && coords[j + 1] == c[1] && coords[j + 2] == c[2] && coords[j + 3] == c[3] && Objects.equals(single.items[0], items[i])) {
					swap(i, --size);
					items[size] = null;
					if (items.length > SMALL && size <= items.length / 4) {
						resize(items.length / 2);
					}
					clear();
					extend(0);
					return;
				}
			}
		}

		/** Sorts objects lo to hi by quadrant, and returns the index after the last object of each. */
		int[] partition(int lo, int hi, double pivotX, double pivotY) {
			byte[] quadrants = new byte[hi - lo];
			int[] ends = new int[5];
			for (int i = lo; i < hi; i++) {
				int q = quadrant(cx(i), cy(i), pivotX, pivotY);
				quadrants[i - lo] = (byte) q;
				ends[q]++;
			}
			int[] next = new int[5]; // where to put the next object of each quadrant
			for (int q = 0, end = lo; q < 5; q++) {
				next[q] = end;
				ends[q] = end += ends[q];
			}
			for (int q = 0; q < 5; q++) {
				for (int i = next[q]; i < ends[q]; i++) {
					// Each swap puts an object in its final place, until one arrives that belongs here.
					for (int to; (to = quadrants[i - lo]) != q;) {
						int j = next[to]++;
						if (quadrants[j - lo] != to) {
							swap(i, j);
							quadrants[i - lo] = quadrants[j - lo];
							quadrants[j - lo] = (byte) to;
						}
					}
				}
			}
			return ends;
		}

		private void swap(int i, int j) {
			if (i != j) {
				Object item = items[i];
				items[i] = items[j];
				items[j] = item;
				for (int k = 0; k < 4; k++) {
					double coord = coords[4 * i + k];
					coords[4 * i + k] = coords[4 * j + k];
					coords[4 * j + k] = coord;
				}
			}
		}
	}

	/** More objects than the tree's capacity, not all sharing a centroid. */
	static final class Node extends Entry {
		/** Children by quadrant, at least two non-null. */
		final Entry[] children = new Entry[5];
		/** The point dividing the quadrants (doubled, as centroids are). */
		double pivotX, pivotY;
		/** How many objects have been added or removed since the pivot was chosen. */
		int updates;
		/** Bounds of the centroids of the objects within. */
		double cMinX, cMinY, cMaxX, cMaxY;

		@Override
		void clear() {
			super.clear();
			cMinX = cMinY = Double.POSITIVE_INFINITY;
			cMaxX = cMaxY = Double.NEGATIVE_INFINITY;
		}

		private void extendCentroids(double minX, double minY, double maxX, double maxY) {
			cMinX = Math.min(cMinX, minX);
			cMinY = Math.min(cMinY, minY);
			cMaxX = Math.max(cMaxX, maxX);
			cMaxY = Math.max(cMaxY, maxY);
		}

		/** Extends the bounds and size (but not the children) to cover objects lo to hi of a bucket. */
		void include(Bucket b, int lo, int hi) {
			// Local variables, as fields would be written back for each object.
			double x1 = minX, y1 = minY, x2 = maxX, y2 = maxY;
			double cx1 = cMinX, cy1 = cMinY, cx2 = cMaxX, cy2 = cMaxY;
			double[] c = b.coords;
			for (int j = 4 * lo; j < 4 * hi; j += 4) {
				double left = c[j], bottom = c[j + 1], right = c[j + 2], top = c[j + 3];
				if (left < x1) {
					x1 = left;
				}
				if (bottom < y1) {
					y1 = bottom;
				}
				if (right > x2) {
					x2 = right;
				}
				if (top > y2) {
					y2 = top;
				}
				double x = left + right, y = bottom + top;
				if (x < cx1) {
					cx1 = x;
				}
				if (y < cy1) {
					cy1 = y;
				}
				if (x > cx2) {
					cx2 = x;
				}
				if (y > cy2) {
					cy2 = y;
				}
			}
			minX = x1;
			minY = y1;
			maxX = x2;
			maxY = y2;
			cMinX = cx1;
			cMinY = cy1;
			cMaxX = cx2;
			cMaxY = cy2;
			size += hi - lo;
		}

		/** The same for all objects of a node. */
		void include(Node n) {
			extend(n.minX, n.minY, n.maxX, n.maxY);
			extendCentroids(n.cMinX, n.cMinY, n.cMaxX, n.cMaxY);
			size += n.size;
		}

		/** The same for all objects of a leaf. */
		void includeLeaf(Bucket b, int capacity) {
			extend(b.minX, b.minY, b.maxX, b.maxY);
			for (int i = 0; i < b.distinct(capacity); i++) {
				double x = b.cx(i), y = b.cy(i);
				extendCentroids(x, y, x, y);
			}
			size += b.size;
		}

		/** Finds the bounds and size anew from the children. */
		void recompute(int capacity) {
			clear();
			size = 0;
			for (Entry e : children) {
				if (e instanceof Node n) {
					include(n);
				} else if (e instanceof Bucket b) {
					includeLeaf(b, capacity);
				}
			}
		}

		/** The only child, or null if there are several. */
		Entry onlyChild() {
			Entry only = null;
			for (Entry e : children) {
				if (e != null) {
					if (only != null) {
						return null;
					}
					only = e;
				}
			}
			return only;
		}

		/** Centre of the MBR. */
		double cx() {
			return minX + maxX;
		}

		double cy() {
			return minY + maxY;
		}

		/** Whether all objects within share a centroid. */
		boolean isConcentric() {
			return cMinX == cMaxX && cMinY == cMaxY;
		}

		/** Whether the bounds might be smaller without an object. */
		boolean isBoundedBy(Bucket single) {
			double[] c = single.coords;
			double x = single.cx(0), y = single.cy(0);
			return c[0] == minX || c[1] == minY || c[2] == maxX || c[3] == maxY || x == cMinX || y == cMinY || x == cMaxX || y == cMaxY;
		}

		/** Whether a point is within the centroids' bounds by a given fraction of their size, along either axis. */
		boolean isCentral(double x, double y, double margin) {
			return isCentral(x, cMinX, cMaxX, margin) || isCentral(y, cMinY, cMaxY, margin);
		}

		private static boolean isCentral(double v, double min, double max, double margin) {
			return min < max && Math.min(v - min, max - v) >= margin * (max - min);
		}

		/**
		 * Whether the query contains the centroid of every object within, in which case
		 * it intersects them all. (If it contains the MBR, it also contains these.)
		 *
		 * <p>
		 * This is safe from rounding. An object left of the query has minX &lt;= maxX &lt;
		 * q.minX, so minX + maxX &lt;= 2 * maxX &lt; 2 * q.minX, where doubling is exact, and
		 * so the sum cannot be rounded past 2 * maxX. If doubling overflows, the query's
		 * bound is beyond any finite centroid.
		 */
		boolean hasCentroidsWithin(Envelope query) {
			return cMinX >= 2 * query.getMinX() && cMaxX <= 2 * query.getMaxX() && cMinY >= 2 * query.getMinY() && cMaxY <= 2 * query.getMaxY();
		}
	}
}
