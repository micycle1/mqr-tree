package com.github.micycle1.mqrtree;

import static com.github.micycle1.mqrtree.ReferenceTree.cx;
import static com.github.micycle1.mqrtree.ReferenceTree.cy;
import static com.github.micycle1.mqrtree.ReferenceTree.mbr;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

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
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Envelope;

import com.github.micycle1.mqrtree.MQRTree.Bucket;
import com.github.micycle1.mqrtree.MQRTree.Entry;
import com.github.micycle1.mqrtree.MQRTree.Node;
import com.github.micycle1.mqrtree.MQRTree.Split;
import com.github.micycle1.mqrtree.ReferenceTree.Item;
import com.github.micycle1.mqrtree.ReferenceTree.Normal;
import com.github.micycle1.mqrtree.ReferenceTree.Ref;

/**
 * Property-based tests of the tree's structure. Every update goes through a
 * {@link Subject}, which afterwards checks every invariant of every node and
 * compares queries with brute force; without slack, it also compares the whole
 * structure with a {@link ReferenceTree}.
 */
public class MQRTreeInvariantTest {

	/** The parameters of a tree. */
	record Config(double slack, int capacity, Split split) {
	}

	/** Capacities are mostly small, so that small trees have several levels. */
	static List<Config> configs() {
		return List.of(new Config(0, 1, Split.MBR), new Config(0.1, 1, Split.MBR), new Config(0.45, 3, Split.MBR), //
				new Config(0, 3, Split.CENTROIDS), new Config(0.45, 2, Split.CENTROIDS), //
				new Config(0, 2, Split.ADAPTIVE), new Config(0.1, 1, Split.ADAPTIVE), new Config(0.45, 4, Split.ADAPTIVE),
				new Config(MQRTree.DEFAULT_SLACK, MQRTree.DEFAULT_CAPACITY, Split.ADAPTIVE));
	}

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

	/** Every kind of data, with every configuration. */
	static Stream<Arguments> cases() {
		Map<String, Function<Random, Envelope>> kinds = new LinkedHashMap<>();
		for (Awkward a : Awkward.values()) {
			kinds.put(a.name(), a::next);
		}
		for (MQRTreeTest.Data d : MQRTreeTest.Data.values()) {
			kinds.put(d.name(), d::next);
		}
		return kinds.entrySet().stream().flatMap(k -> configs().stream().map(c -> Arguments.of(k.getKey(), c, k.getValue())));
	}

	/* ================================ Tests ================================ */

	/** Every public update, interleaved, as the tree repeatedly grows and shrinks. */
	@ParameterizedTest(name = "{0}, {1}")
	@MethodSource("cases")
	public void testMixedUpdates(String kind, Config config, Function<Random, Envelope> data) {
		for (int seed = 0; seed < 3; seed++) {
			Subject s = new Subject(kind, config, seed);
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
	@ParameterizedTest(name = "{0}, {1}")
	@MethodSource("cases")
	public void testAlternatingOppositeEdges(String kind, Config config, Function<Random, Envelope> data) {
		for (int seed = 0; seed < 2; seed++) {
			Subject s = new Subject(kind, config, seed);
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
	@ParameterizedTest(name = "{0}, {1}")
	@MethodSource("cases")
	public void testRemovingExtremalObjects(String kind, Config config, Function<Random, Envelope> data) {
		List<ToDoubleFunction<Envelope>> reaches = List.of(e -> -e.getMinX(), Envelope::getMaxX, e -> -e.getMinY(), Envelope::getMaxY);
		for (int seed = 0; seed < 5; seed++) {
			Subject s = new Subject(kind, config, seed);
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
	@MethodSource("configs")
	public void testNestedRectanglesSharingACorner(Config config) {
		for (int sx : new int[] { -1, 1 }) {
			for (int sy : new int[] { -1, 1 }) {
				for (boolean outwards : new boolean[] { true, false }) {
					Subject s = new Subject("nested towards " + sx + "," + sy, config, 0);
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

	/** A bucket at the root becomes a node, and then a bucket again. */
	@ParameterizedTest
	@MethodSource("configs")
	public void testCenterRootRoundTrip(Config config) {
		for (Envelope intruder : List.of(box(1, 0, 0, 0), box(0, -1, 9, 9), box(100, 100, 5, 5), box(-3, 0, 1, 50))) {
			Subject s = new Subject("intruder " + intruder, config, 0);
			List<Item> concentric = List.of(s.item(box(0, 0, 4, 4)), s.item(box(0, 0, 8, 1)), s.item(box(0, 0, 1, 8)), s.item(box(0, 0, 0, 0)));
			concentric.forEach(s::insert);
			assertBucket(s.tree.root, concentric);

			Item other = s.item(intruder);
			s.insert(other);
			assertEquals(config.capacity < s.present.size(), s.tree.root instanceof Node);
			s.remove(other);
			assertBucket(s.tree.root, concentric);

			// The same, but the bucket changes while the intruder is there.
			Item another = s.item(box(0, 0, 20, 20));
			s.insert(other);
			s.insert(another);
			s.remove(concentric.get(0));
			s.remove(other);
			assertBucket(s.tree.root, List.of(concentric.get(1), concentric.get(2), concentric.get(3), another));

			// Down to one object.
			s.remove(another);
			s.remove(concentric.get(1));
			s.remove(concentric.get(2));
			assertBucket(s.tree.root, List.of(concentric.get(3)));
		}
	}

	/** The same for a bucket deeper in the tree. */
	@ParameterizedTest
	@MethodSource("configs")
	public void testCenterSubtreeRoundTrip(Config config) {
		// With a larger capacity, the bucket need not be concentric.
		assumeTrue(config.capacity <= 3);
		Subject s = new Subject("subtree", config, 0);
		s.insert(s.item(box(100, 100, 0, 0)));
		s.insert(s.item(box(-100, -100, 0, 0)));
		List<Item> concentric = List.of(s.item(box(50, 50, 4, 4)), s.item(box(50, 50, 8, 1)), s.item(box(50, 50, 1, 8)));
		concentric.forEach(s::insert);
		assertBucket(holder(s.tree.root, concentric.get(0)), concentric);

		for (Envelope intruder : List.of(box(51, 50, 0, 0), box(50, 49, 1, 1), box(48, 52, 30, 30))) {
			Item other = s.item(intruder);
			s.insert(other);
			assertBucket(holder(s.tree.root, concentric.get(0)), concentric);
			s.remove(other);
			assertBucket(holder(s.tree.root, concentric.get(0)), concentric);
		}
	}

	/** Which quadrant owns each boundary, stated without reference to any code. */
	@Test
	public void testObjectsExactlyOnBoundaries() {
		Subject s = new Subject("compass", new Config(0, 1, Split.MBR), 0);
		Item frame = s.item(box(0, 0, 8, 8)), n = s.item(box(0, 4, 1, 1)), e = s.item(box(4, 0, 1, 1)), south = s.item(box(0, -4, 1, 1)),
				w = s.item(box(-4, 0, 1, 1));
		for (Item i : List.of(n, e, south, w, frame)) {
			s.insert(i);
		}
		Entry[] children = ((Node) s.tree.root).children;
		assertBucket(children[MQRTree.NW], List.of(n));
		assertBucket(children[MQRTree.NE], List.of(e));
		assertBucket(children[MQRTree.SE], List.of(south));
		assertBucket(children[MQRTree.SW], List.of(w));
		assertBucket(children[MQRTree.EQ], List.of(frame));
	}

	/** The reference must itself be right: Fig. 10 of the paper. */
	@Test
	public void testReferenceGivesThePaperExample() {
		Item[] o = { new Item(1, new Envelope(85, 200, 180, 360)), new Item(2, new Envelope(310, 510, 240, 330)),
				new Item(3, new Envelope(170, 340, 120, 240)), new Item(4, new Envelope(0, 115, 0, 90)), new Item(5, new Envelope(255, 405, 60, 150)),
				new Item(6, new Envelope(390, 470, 0, 90)) };
		Ref five = new Normal(255 + 470, 0 + 150, Arrays.asList(leaf(o[4]), null, null, leaf(o[5]), null));
		assertEquals(new Normal(0 + 510, 0 + 360, Arrays.asList(leaf(o[0]), leaf(o[1]), leaf(o[3]), five, leaf(o[2]))),
				ReferenceTree.build(Arrays.asList(o), 1, Split.MBR));
	}

	private static Ref leaf(Item item) {
		return new ReferenceTree.Leaf(List.of(item));
	}

	/* =============================== Subject =============================== */

	/** A tree and a plain list of what it should hold, checked after every update. */
	private static final class Subject {
		final MQRTree<Item> tree;
		final List<Item> present = new ArrayList<>();
		final Random r;
		private final Config config;
		private final String context;
		private int nextId, updates;

		Subject(String kind, Config config, int seed) {
			this.tree = new MQRTree<>(config.slack, config.capacity, config.split);
			this.config = config;
			this.r = new Random(seed);
			this.context = kind + ", " + config + ", seed " + seed;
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
					// Only one coordinate wrong, which the search may not notice on the way.
					Envelope e = item.env();
					for (Envelope near : List.of(new Envelope(Math.nextDown(e.getMinX()), e.getMaxX(), e.getMinY(), e.getMaxY()),
							new Envelope(e.getMinX(), Math.nextUp(e.getMaxX()), e.getMinY(), e.getMaxY()),
							new Envelope(e.getMinX(), e.getMaxX(), Math.nextDown(e.getMinY()), e.getMaxY()),
							new Envelope(e.getMinX(), e.getMaxX(), e.getMinY(), Math.nextUp(e.getMaxY())))) {
						assertFalse(tree.remove(item, near));
					}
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
				assertEquals(count(present), count(checkInvariants(tree.root, config, "root")), "contents");
			}
			if (config.slack == 0) {
				checkSame(ReferenceTree.build(present, config.capacity, config.split), tree.root, "root");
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
	 * Checks all that must hold for any configuration, recomputing everything from
	 * the objects beneath each node, and returns those objects.
	 */
	private static List<Item> checkInvariants(Entry e, Config config, String path) {
		List<Item> contents = new ArrayList<>();
		if (e instanceof Bucket bucket) {
			contents.addAll(items(bucket));
			assertFalse(contents.isEmpty(), () -> path + " is empty");
			assertTrue(contents.size() <= config.capacity || ReferenceTree.isConcentric(contents), () -> path + " is over capacity");
			for (int i = 0; i < bucket.size; i++) {
				Envelope env = contents.get(i).env();
				checkBounds(path + " object " + i, env.getMinX(), env.getMinY(), env.getMaxX(), env.getMaxY(), Arrays.copyOfRange(bucket.coords, 4 * i, 4 * i + 4));
			}
			for (int i = bucket.size; i < bucket.items.length; i++) {
				assertNull(bucket.items[i], () -> path + " retains a removed object");
			}
		} else {
			Node n = (Node) e;
			assertEquals(5, n.children.length);
			assertTrue(Arrays.stream(n.children).filter(Objects::nonNull).count() >= 2, () -> path + " has fewer than 2 children");
			for (int q = 0; q < 5; q++) {
				if (n.children[q] != null) {
					String childPath = path + "/" + QUADRANTS[q];
					for (Item i : checkInvariants(n.children[q], config, childPath)) {
						assertEquals(q, ReferenceTree.quadrant(cx(i.env()), cy(i.env()), n.pivotX, n.pivotY), () -> "quadrant of " + i + " at " + childPath);
						contents.add(i);
					}
				}
			}
			assertTrue(contents.size() > config.capacity, () -> path + " should be a bucket");
			assertFalse(ReferenceTree.isConcentric(contents), () -> path + " should be a bucket");
			checkBounds(path + " centroid bounds", ReferenceTree.minCx(contents), ReferenceTree.minCy(contents), ReferenceTree.maxCx(contents),
					ReferenceTree.maxCy(contents), n.cMinX, n.cMinY, n.cMaxX, n.cMaxY);
			checkPivot(n, contents, config, path);
			if (contents.stream().allMatch(i -> i.env().getWidth() == 0 && i.env().getHeight() == 0)) {
				checkNoOverlap(n, path);
			}
		}

		Envelope mbr = mbr(contents);
		assertEquals(contents.size(), e.size, () -> path + " size");
		checkBounds(path + " MBR", mbr.getMinX(), mbr.getMinY(), mbr.getMaxX(), mbr.getMaxY(), e.minX, e.minY, e.maxX, e.maxY);
		return contents;
	}

	/** Pivots and centroids are both doubled. With a slack of 0 they must be equal; otherwise, near enough, or changed too little since. */
	private static void checkPivot(Node n, List<Item> contents, Config config, String path) {
		double minCx = ReferenceTree.minCx(contents), maxCx = ReferenceTree.maxCx(contents), minCy = ReferenceTree.minCy(contents),
				maxCy = ReferenceTree.maxCy(contents);
		Envelope mbr = mbr(contents);
		boolean tooSoon = n.updates < config.slack * contents.size();
		boolean nearMbr = Math.abs(cx(mbr) - n.pivotX) <= 2 * config.slack * mbr.getWidth()
				&& Math.abs(cy(mbr) - n.pivotY) <= 2 * config.slack * mbr.getHeight();
		boolean nearCentroids = Math.abs((minCx + maxCx) / 2 - n.pivotX) <= config.slack * (maxCx - minCx)
				&& Math.abs((minCy + maxCy) / 2 - n.pivotY) <= config.slack * (maxCy - minCy);
		boolean valid = switch (config.split) {
			case MBR -> nearMbr;
			case CENTROIDS -> nearCentroids;
			case ADAPTIVE -> ReferenceTree.isNearCorner(cx(mbr), cy(mbr), contents, 0.1) ? nearCentroids : nearMbr;
		};
		assertTrue(valid || tooSoon, () -> path + " pivot is " + n.pivotX + ", " + n.pivotY + " for " + contents);
		assertTrue(n.pivotX >= minCx && n.pivotX <= maxCx && n.pivotY >= minCy && n.pivotY <= maxCy, () -> path + " pivot is outside the centroids");
	}

	/** Compared as primitives, as 0.0 and -0.0 are equally good. */
	private static void checkBounds(String what, double minX, double minY, double maxX, double maxY, double... actual) {
		assertTrue(minX == actual[0] && minY == actual[1] && maxX == actual[2] && maxY == actual[3],
				() -> what + " should be " + List.of(minX, minY, maxX, maxY) + " but is " + Arrays.toString(actual));
	}

	/** Siblings may not even touch. */
	private static void checkNoOverlap(Node n, String path) {
		for (int i = 0; i < 5; i++) {
			for (int j = i + 1; j < 5; j++) {
				Entry a = n.children[i], b = n.children[j];
				if (a != null && b != null) {
					String pair = path + ": " + QUADRANTS[i] + " overlaps " + QUADRANTS[j];
					assertTrue(a.maxX < b.minX || b.maxX < a.minX || a.maxY < b.minY || b.maxY < a.minY, pair);
				}
			}
		}
	}

	/** Checks that a tree has exactly the structure of the reference. */
	private static void checkSame(Ref expected, Entry actual, String path) {
		if (expected == null) {
			assertNull(actual, () -> path + " should be empty");
		} else if (expected instanceof ReferenceTree.Leaf leaf) {
			assertBucket(actual, leaf.items());
		} else {
			Normal normal = (Normal) expected;
			Node n = assertInstanceOf(Node.class, actual, path);
			assertTrue(normal.pivotX() == n.pivotX && normal.pivotY() == n.pivotY, () -> path + " pivot");
			for (int q = 0; q < 5; q++) {
				checkSame(normal.children().get(q), n.children[q], path + "/" + QUADRANTS[q]);
			}
		}
	}

	private static void assertBucket(Entry e, List<Item> expected) {
		assertEquals(count(expected), count(items(assertInstanceOf(Bucket.class, e))), "bucket");
	}

	private static List<Item> items(Bucket b) {
		List<Item> items = new ArrayList<>();
		for (int i = 0; i < b.size; i++) {
			items.add(b.item(i));
		}
		return items;
	}

	/** The bucket holding an item, or null. */
	private static Entry holder(Entry e, Item item) {
		if (e instanceof Bucket b) {
			return items(b).contains(item) ? b : null;
		}
		return e == null ? null : Arrays.stream(((Node) e).children).map(c -> holder(c, item)).filter(Objects::nonNull).findFirst().orElse(null);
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
