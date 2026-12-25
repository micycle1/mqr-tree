package com.github.micycle1.mqrtree;

import static com.github.micycle1.mqrtree.ReferenceTree.cx;
import static com.github.micycle1.mqrtree.ReferenceTree.cy;
import static com.github.micycle1.mqrtree.ReferenceTree.mbr;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.function.Function;
import java.util.function.ToDoubleFunction;
import java.util.stream.DoubleStream;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Envelope;

import com.github.micycle1.mqrtree.MQRTree.Entry;
import com.github.micycle1.mqrtree.MQRTree.Leaf;
import com.github.micycle1.mqrtree.MQRTree.Node;
import com.github.micycle1.mqrtree.ReferenceTree.Center;
import com.github.micycle1.mqrtree.ReferenceTree.Item;
import com.github.micycle1.mqrtree.ReferenceTree.Normal;
import com.github.micycle1.mqrtree.ReferenceTree.Ref;
import com.github.micycle1.mqrtree.ReferenceTree.Single;

/**
 * Property-based tests of the tree's structure. Every update goes through a
 * {@link Subject}, which afterwards checks every invariant of every node and
 * compares queries with brute force; without slack, it also compares the whole
 * structure with a {@link ReferenceTree}.
 */
public class MQRTreeInvariantTest {

	private static final double[] SLACKS = { 0, 0.1, 0.45 };

	private static final String[] QUADRANTS = { "NW", "NE", "SW", "SE", "EQ" };

	/** Data that is awkward for the tree, used along with MQRTreeTest.Data. */
	enum Awkward {
		COINCIDENT_POINTS {
			@Override
			Envelope next(Random r) {
				return r.nextInt(4) > 0 ? box(1, 1, 0, 0) : box(r.nextInt(3), r.nextInt(3), 0, 0);
			}
		},
		HORIZONTAL_POINTS {
			@Override
			Envelope next(Random r) {
				return box(r.nextInt(64), 5, 0, 0);
			}
		},
		VERTICAL_POINTS {
			@Override
			Envelope next(Random r) {
				return box(5, r.nextInt(64), 0, 0);
			}
		},
		/** Centroids at 0 or +-2^i, which repeated halving tends to split at. */
		ON_BOUNDARIES {
			@Override
			Envelope next(Random r) {
				return box(dyadic(r), dyadic(r), r.nextInt(3), r.nextInt(3));
			}

			private int dyadic(Random r) {
				int i = r.nextInt(13) - 6;
				return Integer.signum(i) * (1 << Math.abs(i)) / 2;
			}
		},
		CROSSING_RECTANGLES {
			@Override
			Envelope next(Random r) {
				int length = 20 + r.nextInt(3), width = 1 + r.nextInt(3);
				return r.nextBoolean() ? box(r.nextInt(7), r.nextInt(7), length, width) : box(r.nextInt(7), r.nextInt(7), width, length);
			}
		},
		CONCENTRIC_RECTANGLES {
			@Override
			Envelope next(Random r) {
				int shift = r.nextInt(6) == 0 ? 1 + r.nextInt(3) : 0;
				return box(shift, -shift, r.nextInt(20), r.nextInt(20));
			}
		},
		NESTED_AT_CORNER {
			@Override
			Envelope next(Random r) {
				int size = 1 + r.nextInt(100);
				return new Envelope(0, size, 0, size + r.nextInt(2));
			}
		};

		abstract Envelope next(Random r);
	}

	/** Every kind of data, with every slack. */
	static Stream<Arguments> cases() {
		Map<String, Function<Random, Envelope>> kinds = new LinkedHashMap<>();
		for (Awkward a : Awkward.values()) {
			kinds.put(a.name(), a::next);
		}
		for (MQRTreeTest.Data d : MQRTreeTest.Data.values()) {
			kinds.put(d.name(), d::next);
		}
		return kinds.entrySet().stream().flatMap(k -> DoubleStream.of(SLACKS).mapToObj(s -> Arguments.of(k.getKey(), s, k.getValue())));
	}

	/* ================================ Tests ================================ */

	/** Every public update, interleaved, as the tree repeatedly grows and shrinks. */
	@ParameterizedTest(name = "{0}, slack {1}")
	@MethodSource("cases")
	public void testMixedUpdates(String kind, double slack, Function<Random, Envelope> data) {
		for (int seed = 0; seed < 3; seed++) {
			Subject s = new Subject(kind, slack, seed);
			Random r = s.r;
			for (int i = 0; i < 160; i++) {
				boolean growing = i / 40 % 2 == 0;
				int roll = r.nextInt(100);
				if (roll < 8) {
					List<Item> batch = new ArrayList<>();
					for (int j = r.nextInt(growing ? 20 : 4); j > 0; j--) {
						batch.add(s.item(data.apply(r)));
					}
					s.insertAll(batch);
				} else if (roll < 12) {
					s.removeAbsent(data.apply(r));
				} else if (s.present.isEmpty() || roll < (growing ? 75 : 30)) {
					// Sometimes an object equal to one already present.
					boolean again = !s.present.isEmpty() && r.nextInt(8) == 0;
					s.insert(again ? s.any() : s.item(data.apply(r)));
				} else {
					s.remove(s.any());
				}
			}
			while (!s.present.isEmpty()) {
				s.remove(s.any());
			}
		}
	}

	/**
	 * Outliers come and go on opposite sides, so that the centre swings to and fro,
	 * further each time and then less far.
	 */
	@ParameterizedTest(name = "{0}, slack {1}")
	@MethodSource("cases")
	public void testAlternatingOppositeEdges(String kind, double slack, Function<Random, Envelope> data) {
		for (int seed = 0; seed < 2; seed++) {
			Subject s = new Subject(kind, slack, seed);
			for (int i = 0; i < 30; i++) {
				s.insert(s.item(data.apply(s.r)));
			}
			Envelope core = mbr(s.present);
			double size = Math.max(core.getWidth(), core.getHeight());
			for (int step : new int[] { 1, 2, 3, 4, 5, 6, 5, 4, 3, 2, 1 }) {
				double d = size * Math.scalb(1, step - 4);
				Coordinate mid = core.centre();
				for (boolean horizontal : new boolean[] { true, false }) {
					Item low = s.item(horizontal ? box(core.getMinX() - d, mid.y, 0, 0) : box(mid.x, core.getMinY() - d, 0, 0));
					Item high = s.item(horizontal ? box(core.getMaxX() + d, mid.y, 0, 0) : box(mid.x, core.getMaxY() + d, 0, 0));
					// One edge at a time, then both at once, then one replacing the other.
					s.insert(low);
					s.remove(low);
					s.insert(high);
					s.insert(low);
					s.remove(high);
					s.insert(high);
					s.remove(low);
					s.remove(high);
				}
			}
		}
	}

	/** The MBR contracts with nearly every removal, from each side in turn. */
	@ParameterizedTest(name = "{0}, slack {1}")
	@MethodSource("cases")
	public void testRemovingExtremalObjects(String kind, double slack, Function<Random, Envelope> data) {
		List<ToDoubleFunction<Envelope>> reaches = List.of(e -> -e.getMinX(), Envelope::getMaxX, e -> -e.getMinY(), Envelope::getMaxY);
		for (int seed = 0; seed < 5; seed++) {
			Subject s = new Subject(kind, slack, seed);
			List<Item> batch = new ArrayList<>();
			for (int i = 0; i < 60; i++) {
				batch.add(s.item(data.apply(s.r)));
			}
			s.insertAll(batch);
			// The first seed takes each side in turn; the others keep to one side.
			for (int i = 0; !s.present.isEmpty(); i++) {
				ToDoubleFunction<Envelope> reach = reaches.get(seed == 0 ? i % 4 : seed - 1);
				s.remove(Collections.max(s.present, Comparator.comparingDouble(item -> reach.applyAsDouble(item.env()))));
			}
		}
	}

	/** Nested rectangles make the deepest trees; each shares the given corner. */
	@ParameterizedTest
	@ValueSource(doubles = { 0, 0.1, 0.45 })
	public void testNestedRectanglesSharingACorner(double slack) {
		for (int sx : new int[] { -1, 1 }) {
			for (int sy : new int[] { -1, 1 }) {
				for (boolean outwards : new boolean[] { true, false }) {
					Subject s = new Subject("nested towards " + sx + "," + sy, slack, 0);
					List<Item> items = new ArrayList<>();
					for (int i = 1; i <= 50; i++) {
						items.add(s.item(new Envelope(0, sx * i, 0, sy * i)));
					}
					if (!outwards) {
						Collections.reverse(items);
					}
					items.forEach(s::insert);
					items.forEach(s::remove);
					s.insertAll(items);
					Collections.reverse(items);
					items.forEach(s::remove);
				}
			}
		}
	}

	/** A CENTER node at the root becomes a NORMAL node, and then CENTER again. */
	@ParameterizedTest
	@ValueSource(doubles = { 0, 0.1, 0.45 })
	public void testCenterRootRoundTrip(double slack) {
		for (Envelope intruder : List.of(box(1, 0, 0, 0), box(0, -1, 9, 9), box(100, 100, 5, 5), box(-3, 0, 1, 50))) {
			Subject s = new Subject("intruder " + intruder, slack, 0);
			List<Item> concentric = List.of(s.item(box(0, 0, 4, 4)), s.item(box(0, 0, 8, 1)), s.item(box(0, 0, 1, 8)), s.item(box(0, 0, 0, 0)));
			concentric.forEach(s::insert);
			assertCenter(s.tree.root, concentric);

			Item other = s.item(intruder);
			s.insert(other);
			assertNotNull(assertInstanceOf(Node.class, s.tree.root).children);
			s.remove(other);
			assertCenter(s.tree.root, concentric);

			// The same, but the bucket changes while the intruder is there.
			Item another = s.item(box(0, 0, 20, 20));
			s.insert(other);
			s.insert(another);
			s.remove(concentric.get(0));
			s.remove(other);
			assertCenter(s.tree.root, List.of(concentric.get(1), concentric.get(2), concentric.get(3), another));

			// A bucket of one is no longer a node.
			s.remove(another);
			s.remove(concentric.get(1));
			s.remove(concentric.get(2));
			assertInstanceOf(Leaf.class, s.tree.root);
		}
	}

	/** The same for a CENTER node deeper in the tree. */
	@ParameterizedTest
	@ValueSource(doubles = { 0, 0.1, 0.45 })
	public void testCenterSubtreeRoundTrip(double slack) {
		Subject s = new Subject("subtree", slack, 0);
		s.insert(s.item(box(100, 100, 0, 0)));
		s.insert(s.item(box(-100, -100, 0, 0)));
		List<Item> concentric = List.of(s.item(box(50, 50, 4, 4)), s.item(box(50, 50, 8, 1)), s.item(box(50, 50, 1, 8)));
		concentric.forEach(s::insert);
		assertCenter(holder(s.tree.root, concentric.get(0)), concentric);

		for (Envelope intruder : List.of(box(51, 50, 0, 0), box(50, 49, 1, 1), box(48, 52, 30, 30))) {
			Item other = s.item(intruder);
			s.insert(other);
			assertCenter(holder(s.tree.root, concentric.get(0)), concentric);
			s.remove(other);
			assertCenter(holder(s.tree.root, concentric.get(0)), concentric);
		}
	}

	/** Which quadrant owns each boundary, stated without reference to any code. */
	@Test
	public void testObjectsExactlyOnBoundaries() {
		Subject s = new Subject("compass", 0, 0);
		Item frame = s.item(box(0, 0, 8, 8)), n = s.item(box(0, 4, 1, 1)), e = s.item(box(4, 0, 1, 1)), south = s.item(box(0, -4, 1, 1)),
				w = s.item(box(-4, 0, 1, 1));
		for (Item i : List.of(n, e, south, w, frame)) {
			s.insert(i);
		}
		Entry<Item>[] children = ((Node<Item>) s.tree.root).children;
		assertEquals(n, ((Leaf<Item>) children[MQRTree.NW]).obj);
		assertEquals(e, ((Leaf<Item>) children[MQRTree.NE]).obj);
		assertEquals(south, ((Leaf<Item>) children[MQRTree.SE]).obj);
		assertEquals(w, ((Leaf<Item>) children[MQRTree.SW]).obj);
		assertEquals(frame, ((Leaf<Item>) children[MQRTree.EQ]).obj);
	}

	/** The reference must itself be right: Fig. 10 of the paper. */
	@Test
	public void testReferenceGivesThePaperExample() {
		Item[] o = { new Item(1, new Envelope(85, 200, 180, 360)), new Item(2, new Envelope(310, 510, 240, 330)),
				new Item(3, new Envelope(170, 340, 120, 240)), new Item(4, new Envelope(0, 115, 0, 90)), new Item(5, new Envelope(255, 405, 60, 150)),
				new Item(6, new Envelope(390, 470, 0, 90)) };
		Ref five = new Normal(255 + 470, 0 + 150, Arrays.asList(new Single(o[4]), null, null, new Single(o[5]), null));
		assertEquals(new Normal(0 + 510, 0 + 360, Arrays.asList(new Single(o[0]), new Single(o[1]), new Single(o[3]), five, new Single(o[2]))),
				ReferenceTree.build(Arrays.asList(o)));
	}

	/* =============================== Subject =============================== */

	/** A tree and a plain list of what it should hold, checked after every update. */
	private static final class Subject {
		final MQRTree<Item> tree;
		final List<Item> present = new ArrayList<>();
		final Random r;
		private final double slack;
		private final String context;
		private int nextId, updates;

		Subject(String kind, double slack, int seed) {
			this.tree = new MQRTree<>(slack);
			this.slack = slack;
			this.r = new Random(seed);
			this.context = kind + ", slack " + slack + ", seed " + seed;
		}

		/** An object not yet inserted. */
		Item item(Envelope env) {
			return new Item(nextId++, env);
		}

		/** An object that is present. */
		Item any() {
			return present.get(r.nextInt(present.size()));
		}

		void insert(Item item) {
			update("insert " + item, () -> {
				tree.insert(item, item.env());
				present.add(item);
			});
		}

		void insertAll(List<Item> items) {
			update("insertAll " + items, () -> {
				tree.insertAll(items, Item::env);
				present.addAll(items);
			});
		}

		void remove(Item item) {
			update("remove " + item, () -> {
				assertTrue(present.remove(item), "bad test: not present");
				assertTrue(tree.remove(item, item.env()), "not found");
			});
		}

		/** Tries to remove a new object, and one present but with the wrong envelope. */
		void removeAbsent(Envelope env) {
			update("remove absent " + env, () -> {
				assertFalse(tree.remove(item(env), env));
				if (!present.isEmpty()) {
					Item item = any();
					Envelope wrong = new Envelope(item.env());
					wrong.expandBy(Math.max(1, Math.ulp(wrong.getMaxX()) * 4));
					assertFalse(tree.remove(item, wrong));
				}
			});
		}

		private void update(String description, Runnable action) {
			updates++;
			try {
				action.run();
				check();
			} catch (AssertionError | RuntimeException e) {
				throw new AssertionError(context + ", update " + updates + " (" + description + "): " + e, e);
			}
		}

		private void check() {
			assertEquals(present.size(), tree.size(), "size");
			assertEquals(present.isEmpty(), tree.isEmpty());
			if (present.isEmpty()) {
				assertNull(tree.root);
			} else {
				assertEquals(count(present), count(checkInvariants(tree.root, slack, "root")), "contents");
			}
			if (slack == 0) {
				checkSame(ReferenceTree.build(present), tree.root, "root");
			}
			for (int i = 0; i < 2; i++) {
				checkRangeSearch();
				checkKnn();
			}
		}

		private void checkRangeSearch() {
			Envelope query = present.isEmpty() ? box(0, 0, 1, 1) : new Envelope(any().env());
			if (!present.isEmpty()) {
				if (r.nextInt(3) == 0) {
					// Only touching the right edge of an object.
					query = new Envelope(query.getMaxX(), query.getMaxX() + query.getWidth(), query.getMinY(), query.getMaxY());
				} else {
					query.expandToInclude(any().env());
				}
			}
			List<Item> expected = new ArrayList<>();
			for (Item i : present) {
				if (i.env().intersects(query)) {
					expected.add(i);
				}
			}
			assertEquals(count(expected), count(tree.search(query)), "search " + query);
		}

		private void checkKnn() {
			Coordinate p = new Coordinate(0, 0);
			if (!present.isEmpty()) {
				p = r.nextBoolean() ? any().env().centre() : new Coordinate(any().env().getMaxX(), any().env().getMinY());
			}
			Coordinate query = p;
			int k = 1 + r.nextInt(present.size() + 2);
			List<Item> found = tree.knnSearch(query, k);
			// With equal distances, and nothing returned that should not be, only ties can differ.
			assertEquals(present.stream().map(i -> distanceSq(i.env(), query)).sorted().limit(k).toList(),
					found.stream().map(i -> distanceSq(i.env(), query)).toList(), k + "-NN of " + query);
			Map<Item, Integer> available = count(present);
			count(found).forEach((item, n) -> assertTrue(n <= available.getOrDefault(item, 0), () -> "k-NN gave " + n + " of " + item));
		}
	}

	/* =============================== Checks ================================ */

	/**
	 * Checks all that must hold with any slack, recomputing everything from the
	 * objects beneath each node, and returns those objects.
	 */
	private static List<Item> checkInvariants(Entry<Item> e, double slack, String path) {
		assertFalse(e.isDirty(), () -> path + " is dirty");
		List<Item> contents = new ArrayList<>();
		if (e instanceof Leaf<Item> leaf) {
			contents.add(leaf.obj);
		} else {
			Node<Item> n = (Node<Item>) e;
			assertTrue((n.bucket == null) != (n.children == null), () -> path + " must be either NORMAL or CENTER");
			if (n.bucket != null) {
				for (Leaf<Item> leaf : n.bucket) {
					contents.addAll(checkInvariants(leaf, slack, path + "/bucket"));
				}
				assertTrue(contents.size() >= 2, () -> path + " has a bucket of " + contents.size());
				Envelope first = contents.get(0).env();
				assertTrue(contents.stream().allMatch(i -> cx(i.env()) == cx(first) && cy(i.env()) == cy(first)), () -> path + " is not concentric");
			} else {
				assertEquals(5, n.children.length);
				assertTrue(Arrays.stream(n.children).filter(Objects::nonNull).count() >= 2, () -> path + " has fewer than 2 children");
				for (int q = 0; q < 5; q++) {
					if (n.children[q] != null) {
						String childPath = path + "/" + QUADRANTS[q];
						for (Item i : checkInvariants(n.children[q], slack, childPath)) {
							assertEquals(q, ReferenceTree.quadrant(cx(i.env()), cy(i.env()), n.pivotX, n.pivotY), () -> "quadrant of " + i + " at " + childPath);
							contents.add(i);
						}
					}
				}
			}
		}

		Envelope mbr = mbr(contents);
		assertEquals(contents.size(), e.size(), () -> path + " size");
		checkBounds(path + " MBR", mbr.getMinX(), mbr.getMinY(), mbr.getMaxX(), mbr.getMaxY(), e.minX, e.minY, e.maxX, e.maxY);
		checkBounds(path + " centroid bounds", contents.stream().mapToDouble(i -> cx(i.env())).min().getAsDouble(),
				contents.stream().mapToDouble(i -> cy(i.env())).min().getAsDouble(), contents.stream().mapToDouble(i -> cx(i.env())).max().getAsDouble(),
				contents.stream().mapToDouble(i -> cy(i.env())).max().getAsDouble(), e.cMinX(), e.cMinY(), e.cMaxX(), e.cMaxY());

		if (e instanceof Node<Item> n && n.children != null) {
			// Pivots and centroids are both doubled. With a slack of 0 they must be equal.
			assertTrue(Math.abs(cx(mbr) - n.pivotX) <= 2 * slack * mbr.getWidth(), () -> path + " pivot x is " + n.pivotX + ", centre " + cx(mbr));
			assertTrue(Math.abs(cy(mbr) - n.pivotY) <= 2 * slack * mbr.getHeight(), () -> path + " pivot y is " + n.pivotY + ", centre " + cy(mbr));
			if (contents.stream().allMatch(i -> i.env().getWidth() == 0 && i.env().getHeight() == 0)) {
				checkNoOverlap(n, path);
			}
		}
		return contents;
	}

	/** Compared as primitives, as 0.0 and -0.0 are equally good. */
	private static void checkBounds(String what, double minX, double minY, double maxX, double maxY, double... actual) {
		assertTrue(minX == actual[0] && minY == actual[1] && maxX == actual[2] && maxY == actual[3],
				() -> what + " should be " + List.of(minX, minY, maxX, maxY) + " but is " + Arrays.toString(actual));
	}

	/** Siblings may not even touch. */
	private static void checkNoOverlap(Node<Item> n, String path) {
		for (int i = 0; i < 5; i++) {
			for (int j = i + 1; j < 5; j++) {
				Entry<Item> a = n.children[i], b = n.children[j];
				if (a != null && b != null) {
					String pair = path + ": " + QUADRANTS[i] + " overlaps " + QUADRANTS[j];
					assertTrue(a.maxX < b.minX || b.maxX < a.minX || a.maxY < b.minY || b.maxY < a.minY, pair);
				}
			}
		}
	}

	/** Checks that a tree has exactly the structure of the reference. */
	private static void checkSame(Ref expected, Entry<Item> actual, String path) {
		if (expected == null) {
			assertNull(actual, () -> path + " should be empty");
		} else if (expected instanceof Single single) {
			assertInstanceOf(Leaf.class, actual, path);
			assertEquals(single.item(), ((Leaf<Item>) actual).obj, path);
		} else if (expected instanceof Center center) {
			assertInstanceOf(Node.class, actual, path);
			assertCenter(actual, center.items());
		} else {
			Normal normal = (Normal) expected;
			assertInstanceOf(Node.class, actual, path);
			Node<Item> n = (Node<Item>) actual;
			assertNotNull(n.children, () -> path + " should be NORMAL");
			assertTrue(normal.pivotX() == n.pivotX && normal.pivotY() == n.pivotY, () -> path + " pivot");
			for (int q = 0; q < 5; q++) {
				checkSame(normal.children().get(q), n.children[q], path + "/" + QUADRANTS[q]);
			}
		}
	}

	private static void assertCenter(Entry<Item> e, List<Item> expected) {
		Node<Item> n = (Node<Item>) e;
		assertNotNull(n.bucket, "should be CENTER");
		assertEquals(count(expected), count(n.bucket.stream().map(l -> l.obj).toList()), "bucket");
	}

	/** The CENTER node holding an item, or null. */
	private static Entry<Item> holder(Entry<Item> e, Item item) {
		if (!(e instanceof Node<Item> n)) {
			return null;
		}
		if (n.bucket != null) {
			return n.bucket.stream().anyMatch(l -> l.obj.equals(item)) ? n : null;
		}
		return Arrays.stream(n.children).map(c -> holder(c, item)).filter(Objects::nonNull).findFirst().orElse(null);
	}

	/** An unordered multiset. */
	private static Map<Item, Integer> count(Collection<Item> items) {
		Map<Item, Integer> counts = new HashMap<>();
		items.forEach(i -> counts.merge(i, 1, Integer::sum));
		return counts;
	}

	private static double distanceSq(Envelope e, Coordinate p) {
		double dx = p.x < e.getMinX() ? e.getMinX() - p.x : p.x > e.getMaxX() ? p.x - e.getMaxX() : 0;
		double dy = p.y < e.getMinY() ? e.getMinY() - p.y : p.y > e.getMaxY() ? p.y - e.getMaxY() : 0;
		return dx * dx + dy * dy;
	}

	/** The rectangle with a given centre and half-extents; a point if they are 0. */
	private static Envelope box(double x, double y, double halfWidth, double halfHeight) {
		return new Envelope(x - halfWidth, x + halfWidth, y - halfHeight, y + halfHeight);
	}
}
