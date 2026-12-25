package com.github.micycle1.mqrtree;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.ConcurrentModificationException;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Random;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Envelope;
import org.locationtech.jts.geom.LineSegment;

import com.github.micycle1.mqrtree.MQRTree.Bucket;
import com.github.micycle1.mqrtree.MQRTree.DistanceToItem;
import com.github.micycle1.mqrtree.MQRTree.Entry;
import com.github.micycle1.mqrtree.MQRTree.Node;
import com.github.micycle1.mqrtree.MQRTree.Split;

public class MQRTreeTest {

	private record Item(int id, Envelope env) {
	}

	/** Kinds of data, chosen to include many ties and degenerate cases. */
	enum Data {
		POINTS {
			@Override
			Envelope next(Random r) {
				return point(r.nextDouble() * 1000, r.nextDouble() * 1000);
			}
		},
		RECTANGLES {
			@Override
			Envelope next(Random r) {
				double x = r.nextDouble() * 1000, y = r.nextDouble() * 1000;
				return new Envelope(x, x + r.nextDouble() * 100, y, y + r.nextDouble() * 100);
			}
		},
		/** Long thin rectangles: many crosses, and MBR centres far from centroids. */
		SLIVERS {
			@Override
			Envelope next(Random r) {
				double x = r.nextDouble() * 1000, y = r.nextDouble() * 1000;
				boolean wide = r.nextBoolean();
				return new Envelope(x, x + (wide ? 800 : 1), y, y + (wide ? 1 : 800));
			}
		},
		/** Points on a small grid: many duplicates, and centroids on centre lines. */
		GRID_POINTS {
			@Override
			Envelope next(Random r) {
				return point(r.nextInt(8), r.nextInt(8));
			}
		},
		GRID_RECTANGLES {
			@Override
			Envelope next(Random r) {
				int x = r.nextInt(8), y = r.nextInt(8);
				return new Envelope(x, x + r.nextInt(5), y, y + r.nextInt(5));
			}
		},
		COLLINEAR {
			@Override
			Envelope next(Random r) {
				return point(r.nextInt(500), 3);
			}
		},
		/** Spans a huge range of magnitudes, both signs. */
		EXPONENTIAL {
			@Override
			Envelope next(Random r) {
				return point(Math.scalb(r.nextDouble() - 0.5, r.nextInt(200) - 100), Math.scalb(r.nextDouble() - 0.5, r.nextInt(200) - 100));
			}
		},
		/** Neighbouring doubles, where midpoints cannot be represented. */
		ADJACENT_DOUBLES {
			@Override
			Envelope next(Random r) {
				double x = 1e9 + r.nextInt(6) * Math.ulp(1e9), y = 1e9 + r.nextInt(6) * Math.ulp(1e9);
				return new Envelope(x, x + r.nextInt(3) * Math.ulp(1e9), y, y + r.nextInt(3) * Math.ulp(1e9));
			}
		};

		abstract Envelope next(Random r);
	}

	private static Envelope point(double x, double y) {
		return new Envelope(x, x, y, y);
	}

	private static List<Item> items(Data data, int n, Random r) {
		List<Item> items = new ArrayList<>();
		for (int i = 0; i < n; i++) {
			items.add(new Item(i, data.next(r)));
		}
		return items;
	}

	/**
	 * After every single insertion and removal, the tree must equal the one given by
	 * the definition.
	 */
	@ParameterizedTest
	@EnumSource
	public void testEveryUpdateGivesTheCanonicalTree(Data data) {
		for (int seed = 0; seed < 20; seed++) {
			Random r = new Random(seed);
			List<Item> pending = items(data, 150, r);
			List<Item> present = new ArrayList<>();
			MQRTree<Item> tree = paperTree(0);
			while (!pending.isEmpty()) {
				if (!present.isEmpty() && r.nextInt(3) == 0) {
					Item item = present.remove(r.nextInt(present.size()));
					assertTrue(tree.remove(item, item.env));
				} else {
					Item item = pending.remove(pending.size() - 1);
					tree.insert(item, item.env);
					present.add(item);
				}
				assertCanonical(present, tree);
			}
			Collections.shuffle(present, r);
			while (!present.isEmpty()) {
				Item item = present.remove(present.size() - 1);
				assertTrue(tree.remove(item, item.env));
				assertCanonical(present, tree);
			}
			assertTrue(tree.isEmpty());
		}
	}

	/** With slack, the shape depends on history but must still be valid. */
	@ParameterizedTest
	@EnumSource
	public void testEveryUpdateWithSlackGivesAValidTree(Data data) {
		for (int seed = 0; seed < 20; seed++) {
			Random r = new Random(seed);
			double slack = new double[] { 0.01, 0.1, 0.25, 0.49 }[seed % 4];
			List<Item> pending = items(data, 150, r);
			if (seed % 3 == 0) {
				pending.sort((a, b) -> Double.compare(a.env.getMinX(), b.env.getMinX()));
			}
			List<Item> present = new ArrayList<>();
			MQRTree<Item> tree = paperTree(slack);
			while (!pending.isEmpty() || !present.isEmpty()) {
				if (pending.isEmpty() || !present.isEmpty() && r.nextInt(3) == 0) {
					Item item = present.remove(r.nextInt(present.size()));
					assertTrue(tree.remove(item, item.env));
				} else {
					Item item = pending.remove(pending.size() - 1);
					tree.insert(item, item.env);
					present.add(item);
				}
				if (present.isEmpty()) {
					assertTrue(tree.isEmpty());
				} else {
					assertEquals(new HashSet<>(present), new HashSet<>(assertValid(tree.root, slack)));
					assertEquals(present.size(), tree.size());
				}
			}
		}
	}

	@ParameterizedTest
	@EnumSource
	public void testLargerTrees(Data data) {
		Random r = new Random(7);
		List<Item> items = items(data, 5000, r);
		MQRTree<Item> bulk = paperTree(0);
		bulk.insertAll(items, Item::env);
		assertCanonical(items, bulk);
		for (int order = 0; order < 3; order++) {
			if (order == 1) {
				items.sort((a, b) -> Double.compare(a.env.getMinX(), b.env.getMinX()));
			} else if (order == 2) {
				Collections.shuffle(items, r);
			}
			MQRTree<Item> tree = paperTree(0);
			items.forEach(i -> tree.insert(i, i.env));
			assertCanonical(items, tree);
		}
	}

	@ParameterizedTest
	@EnumSource
	public void testQueriesMatchBruteForce(Data data) {
		assertQueriesMatchBruteForce(data, paperTree(0));
		assertQueriesMatchBruteForce(data, new MQRTree<>(0.1, 3, Split.CENTROIDS));
		assertQueriesMatchBruteForce(data, new MQRTree<>());
	}

	private static void assertQueriesMatchBruteForce(Data data, MQRTree<Item> tree) {
		Random r = new Random(3);
		List<Item> items = items(data, 2000, r);
		items.forEach(i -> tree.insert(i, i.env));
		for (int i = 0; i < 300; i++) {
			Envelope query = new Envelope(data.next(r));
			query.expandToInclude(data.next(r));
			List<Item> found = tree.search(query);
			assertEquals(items.stream().filter(o -> o.env.intersects(query)).collect(Collectors.toSet()), new HashSet<>(found));
			assertEquals(new HashSet<>(found).size(), found.size(), "duplicates");

			// Compare distances rather than objects, as ties are broken arbitrarily.
			Coordinate p = data.next(r).centre();
			int k = 1 + r.nextInt(30);
			Envelope pEnv = new Envelope(p);
			assertEquals(items.stream().map(o -> o.env.distance(pEnv)).sorted().limit(k).toList(),
					tree.knnSearch(p, k).stream().map(o -> o.env.distance(pEnv)).toList());
		}
	}

	@ParameterizedTest
	@EnumSource
	public void testInsertAll(Data data) {
		for (int seed = 0; seed < 40; seed++) {
			Random r = new Random(seed);
			double slack = seed % 2 == 0 ? 0 : 0.1;
			MQRTree<Item> tree = paperTree(slack);
			List<Item> pending = items(data, 600, r);
			List<Item> present = new ArrayList<>();
			while (!pending.isEmpty()) {
				// Batches both smaller and larger than the tree, some of them empty.
				List<Item> batch = pending.subList(0, Math.min(pending.size(), r.nextInt(1 << r.nextInt(9))));
				tree.insertAll(batch, Item::env);
				present.addAll(batch);
				batch.clear();
				for (int i = r.nextInt(3); i > 0 && !present.isEmpty(); i--) {
					Item item = present.remove(r.nextInt(present.size()));
					assertTrue(tree.remove(item, item.env));
				}
				if (slack == 0) {
					assertCanonical(present, tree);
				} else if (!present.isEmpty()) {
					assertEquals(new HashSet<>(present), new HashSet<>(assertValid(tree.root, slack)));
					assertEquals(present.size(), tree.size());
				}
			}
		}
	}

	/** Two crossing rectangles have the same MBR as each other's union. */
	@Test
	public void testCross() {
		MQRTree<String> tree = paperTree(0);
		tree.insert("horizontal", new Envelope(0, 10, 6, 8));
		tree.insert("vertical", new Envelope(6, 8, 0, 10));
		assertTrue(tree.root instanceof Node);
		assertEquals(2, tree.search(new Envelope(0, 10, 0, 10)).size());
	}

	/** The example of section 3.5 and Fig. 10 of the paper. */
	@Test
	public void testPaperExample() {
		MQRTree<Integer> tree = paperTree(0);
		tree.insert(1, new Envelope(85, 200, 180, 360));
		tree.insert(2, new Envelope(310, 510, 240, 330));
		tree.insert(3, new Envelope(170, 340, 120, 240));
		assertChildren(tree.root, 1, 2, 3, null, null);

		// The centre moves onto object 3, which moves to EQ.
		tree.insert(4, new Envelope(0, 115, 0, 90));
		assertChildren(tree.root, 1, 2, 4, null, 3);
		tree.insert(5, new Envelope(255, 405, 60, 150));
		assertChildren(tree.root, 1, 2, 4, 5, 3);

		// Objects 5 and 6 share a new node.
		tree.insert(6, new Envelope(390, 470, 0, 90));
		Node root = (Node) tree.root;
		assertChildren(root.children[MQRTree.SE], 5, null, null, 6, null);
	}

	/** A property claimed by the paper: no overlap between regions, for points. */
	@Test
	public void testPointsHaveNoOverlap() {
		List<Item> items = items(Data.POINTS, 5000, new Random(1));
		for (double slack : new double[] { 0, 0.1, 0.4 }) {
			MQRTree<Item> tree = new MQRTree<>(slack);
			items.forEach(i -> tree.insert(i, i.env));
			assertNoOverlap(tree.root);
		}
	}

	@Test
	public void testCoincidentObjects() {
		MQRTree<Integer> tree = new MQRTree<>(0);
		for (int i = 0; i < 1000; i++) {
			tree.insert(i, point(5, 5));
		}
		assertEquals(1000, tree.search(point(5, 5)).size());
		assertTrue(tree.remove(500, point(5, 5)));
		assertFalse(tree.remove(500, point(5, 5)));
		assertEquals(999, tree.size());
	}

	@Test
	public void testEmptyAndInvalid() {
		MQRTree<String> tree = new MQRTree<>(0);
		assertTrue(tree.search(new Envelope(0, 1, 0, 1)).isEmpty());
		assertTrue(tree.knnSearch(new Coordinate(0, 0), 3).isEmpty());
		assertFalse(tree.remove("a", point(0, 0)));
		assertThrows(IllegalArgumentException.class, () -> new MQRTree<>(0.5));
		assertThrows(IllegalArgumentException.class, () -> new MQRTree<>(0.1, 0, Split.MBR));
		assertThrows(IllegalArgumentException.class, () -> tree.insert("a", new Envelope()));
		assertThrows(IllegalArgumentException.class, () -> tree.insert("a", point(Double.NaN, 0)));
		tree.insert("a", point(0, 0));
		assertFalse(tree.remove("a", point(1, 0)));
		assertFalse(tree.remove("b", point(0, 0)));
		assertEquals(List.of("a"), tree.knnSearch(new Coordinate(9, 9), 3));
		assertEquals(List.of("a"), tree.knnSearch(new Coordinate(9, 9), Integer.MAX_VALUE));
		tree.insert("wide", new Envelope(-5, 5, -5, 5));
		assertTrue(tree.search(new Envelope()).isEmpty());
		assertTrue(tree.remove("wide", new Envelope(-5, 5, -5, 5)));

		// A failed batch leaves the tree as it was.
		assertThrows(IllegalArgumentException.class, () -> tree.insertAll(List.of("b", "c"), s -> s.equals("b") ? point(1, 1) : new Envelope()));
		assertEquals(List.of("a"), tree.search(new Envelope(-9, 9, -9, 9)));
	}

	/** For MBR splits the depth would be 20,000, enough to overflow the stack. */
	@Test
	public void testNestedRectanglesAreNotDeep() {
		for (Split split : List.of(Split.CENTROIDS, Split.ADAPTIVE)) {
			for (int order = 0; order < 3; order++) {
				List<Item> items = new ArrayList<>();
				for (int i = 1; i <= 20_000; i++) {
					items.add(new Item(i, new Envelope(0, i, 0, i)));
				}
				if (order == 1) {
					Collections.reverse(items);
				} else if (order == 2) {
					Collections.shuffle(items, new Random(1));
				}
				MQRTree<Item> tree = new MQRTree<>(0.1, 16, split);
				items.forEach(i -> tree.insert(i, i.env));
				assertTrue(depth(tree.root) < 40, () -> split + ": " + depth(tree.root));
				assertEquals(1, tree.search(point(20_000, 20_000)).size());
			}
		}
	}

	/** An object far from the others moves the centre a long way, but must not cause the whole tree to be reorganised each time. */
	@Test
	public void testOutliersComeAndGoCheaply() {
		for (Split split : Split.values()) {
			Random r = new Random(1);
			MQRTree<Item> tree = new MQRTree<>(0.1, 16, split);
			tree.insertAll(items(Data.RECTANGLES, 20_000, r), Item::env);
			Entry root = tree.root;
			for (int i = 0; i < 900; i++) { // 1800 updates, under a tenth of the size
				Item outlier = new Item(-1, point(1500 + r.nextInt(1000), 500));
				tree.insert(outlier, outlier.env);
				assertTrue(tree.remove(outlier, outlier.env));
				assertSame(root, tree.root);
			}
		}
	}

	/** But the tree must keep up with a lasting drift. */
	@Test
	public void testSortedInsertionKeepsTheTreeInShape() {
		for (Split split : Split.values()) {
			MQRTree<Item> tree = new MQRTree<>(0.1, 16, split);
			for (int i = 0; i < 20_000; i++) {
				tree.insert(new Item(i, point(i, i)), point(i, i));
			}
			assertTrue(depth(tree.root) < 20, () -> split + ": " + depth(tree.root));
			for (Entry child : ((Node) tree.root).children) {
				assertTrue(child == null || child.size < 15_000, () -> split + ": lopsided");
			}
		}
	}

	/** A pile of coincident objects is never copied, however large. */
	@Test
	public void testNeighbourOfCoincidentObjects() {
		MQRTree<Integer> tree = new MQRTree<>(0);
		for (int i = 0; i < 1000; i++) {
			tree.insert(i, point(1, 1));
		}
		Entry pile = tree.root;
		tree.insert(-1, point(2, 3));
		assertTrue(Arrays.asList(((Node) tree.root).children).contains(pile));
		assertTrue(tree.remove(-1, point(2, 3)));
		assertSame(pile, tree.root);
		assertEquals(1000, tree.search(point(1, 1)).size());
	}

	/** Deep trees: centroids over the whole range of a double. */
	@Test
	public void testExponentialSpacing() {
		for (Split split : Split.values()) {
			MQRTree<Item> tree = new MQRTree<>(0.1, 1, split);
			List<Item> items = new ArrayList<>();
			for (int i = -1074; i < 1022; i++) {
				items.add(new Item(i, point(Math.scalb(1.0, i), Math.scalb(1.0, i))));
			}
			items.forEach(i -> tree.insert(i, i.env));
			assertEquals(items.size(), tree.search(new Envelope(0, Double.MAX_VALUE, 0, Double.MAX_VALUE)).size());
			assertEquals(List.of(items.get(0)), tree.knnSearch(new Coordinate(0, 0), 1));
			items.forEach(i -> assertTrue(tree.remove(i, i.env)));
			assertTrue(tree.isEmpty());
		}
	}

	/** The bounds of a double, where sums of coordinates can overflow. */
	@Test
	public void testHugeCoordinates() {
		double huge = Double.MAX_VALUE / 2;
		for (Split split : Split.values()) {
			for (double slack : new double[] { 0, 0.1 }) {
				Random r = new Random(1);
				MQRTree<Item> tree = new MQRTree<>(slack, 2, split);
				List<Item> items = new ArrayList<>();
				for (int i = 0; i < 300; i++) {
					items.add(new Item(i, new Envelope(huge * (2 * r.nextDouble() - 1), huge * (2 * r.nextDouble() - 1), huge * (2 * r.nextDouble() - 1),
							huge * (2 * r.nextDouble() - 1))));
				}
				items.forEach(i -> tree.insert(i, i.env));
				for (Item query : items) {
					assertEquals(items.stream().filter(i -> i.env.intersects(query.env)).collect(Collectors.toSet()), new HashSet<>(tree.search(query.env)));
				}
				assertEquals(300, tree.search(new Envelope(-Double.MAX_VALUE, Double.MAX_VALUE, -Double.MAX_VALUE, Double.MAX_VALUE)).size());
				assertEquals(300, tree.search(new Envelope(Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY)).size());
				items.forEach(i -> assertTrue(tree.remove(i, i.env)));
				assertTrue(tree.isEmpty());
			}
		}
	}

	/** Queries that only just touch or miss objects, in which rounding could mislead a test of centroids. */
	@Test
	public void testQueriesBetweenAdjacentDoubles() {
		for (double at : new double[] { 0, Double.MIN_VALUE, 1, -1, 1 / 3d, 1e300, Double.MIN_NORMAL }) {
			double[] v = new double[7];
			v[0] = at;
			for (int i = 1; i < v.length; i++) {
				v[i] = Math.nextUp(v[i - 1]);
			}
			MQRTree<Item> tree = new MQRTree<>(0.1, 1, Split.ADAPTIVE);
			List<Item> items = new ArrayList<>();
			for (int i = 0; i < v.length; i++) {
				for (int j = i; j < v.length; j++) {
					items.add(new Item(items.size(), new Envelope(v[i], v[j], v[j], v[i])));
				}
			}
			tree.insertAll(items, Item::env);
			for (int i = 0; i < v.length; i++) {
				for (int j = i; j < v.length; j++) {
					for (Envelope query : List.of(new Envelope(v[i], v[j], v[0], v[6]), new Envelope(v[0], v[6], v[i], v[j]), new Envelope(v[i], v[j], v[i], v[j]))) {
						assertEquals(items.stream().filter(o -> o.env.intersects(query)).collect(Collectors.toSet()), new HashSet<>(tree.search(query)));
					}
				}
			}
		}
	}

	@ParameterizedTest
	@EnumSource
	public void testNearestIterator(Data data) {
		Random r = new Random(5);
		List<Item> items = items(data, 1000, r);
		MQRTree<Item> tree = MQRTree.build(items, Item::env);
		for (int i = 0; i < 10; i++) {
			Coordinate p = data.next(r).centre();
			List<Item> found = new ArrayList<>();
			tree.nearest(p).forEachRemaining(found::add);
			assertEquals(new HashSet<>(items), new HashSet<>(found));
			assertEquals(items.size(), found.size());
			assertEquals(items.stream().map(o -> distanceSquared(o.env, p)).sorted().toList(), found.stream().map(o -> distanceSquared(o.env, p)).toList());
			assertEquals(found.stream().map(o -> distanceSquared(o.env, p)).toList(),
					tree.knnSearch(p, items.size()).stream().map(o -> distanceSquared(o.env, p)).toList());
		}
	}

	@Test
	public void testNearestIteratorContract() {
		MQRTree<String> tree = new MQRTree<>();
		Iterator<String> none = tree.nearest(new Coordinate(0, 0));
		assertFalse(none.hasNext());
		assertThrows(NoSuchElementException.class, none::next);

		tree.insert("a", point(1, 0));
		tree.insert(null, point(2, 0));
		tree.insert("c", point(3, 0));
		Iterator<String> all = tree.nearest(new Coordinate(0, 0));
		assertEquals("a", all.next());
		assertFalse(tree.remove("absent", point(9, 9))); // not a modification
		tree.insertAll(List.<String>of(), s -> point(0, 0));
		assertEquals(null, all.next());
		assertEquals("c", all.next());
		assertThrows(NoSuchElementException.class, all::next);

		for (Runnable update : List.<Runnable>of(() -> tree.insert("d", point(4, 0)), () -> tree.remove("d", point(4, 0)),
				() -> tree.insertAll(List.of("d"), s -> point(4, 0)))) {
			Iterator<String> stale = tree.nearest(new Coordinate(0, 0));
			stale.next();
			update.run();
			assertThrows(ConcurrentModificationException.class, stale::next);
		}
	}

	@ParameterizedTest
	@EnumSource
	public void testDistanceFunctions(Data data) {
		// Both are to one corner, which is often far from the nearest part of the envelope.
		DistanceToItem<Item> euclidean = (q, i) -> Math.hypot(q.x - i.env.getMinX(), q.y - i.env.getMinY());
		DistanceToItem<Item> manhattan = (q, i) -> Math.abs(q.x - i.env.getMinX()) + Math.abs(q.y - i.env.getMinY());
		Random r = new Random(11);
		List<Item> items = items(data, 1000, r);
		MQRTree<Item> tree = MQRTree.build(items, Item::env);
		for (DistanceToItem<Item> distance : List.of(euclidean, manhattan)) {
			for (int i = 0; i < 20; i++) {
				Coordinate p = data.next(r).centre();
				double[] expected = items.stream().mapToDouble(o -> distance.distance(p, o)).sorted().toArray();

				List<Item> all = new ArrayList<>();
				tree.nearest(p, distance).forEachRemaining(all::add);
				assertEquals(items.size(), all.size());
				assertEquals(new HashSet<>(items), new HashSet<>(all));
				assertDistances(expected, all, p, distance);

				int k = 1 + r.nextInt(30);
				List<Item> measured = new ArrayList<>();
				List<Item> found = tree.knnSearch(p, k, (q, o) -> {
					measured.add(o);
					return distance.distance(q, o);
				});
				assertEquals(k, found.size());
				assertDistances(expected, found, p, distance);
				assertEquals(new HashSet<>(measured).size(), measured.size(), "measured twice");
				double furthest = expected[k - 1] * (1 + 1e-12);
				assertTrue(measured.stream().allMatch(o -> Math.sqrt(distanceSquared(o.env, p)) <= furthest), "measured needlessly");

				// Exactly as far as some object, which must be included despite rounding.
				double max = expected[r.nextInt(expected.length)];
				measured.clear();
				List<Item> within = tree.rangeQuery(p, max, (q, o) -> {
					measured.add(o);
					return distance.distance(q, o);
				});
				assertEquals(items.stream().filter(o -> distance.distance(p, o) <= max).collect(Collectors.toSet()), new HashSet<>(within));
				assertEquals(new HashSet<>(within).size(), within.size(), "duplicates");
				assertEquals(new HashSet<>(measured).size(), measured.size(), "measured twice");
				assertTrue(measured.stream().allMatch(o -> Math.sqrt(distanceSquared(o.env, p)) <= max * (1 + 1e-12)), "measured needlessly");
			}
		}
	}

	/** Allows for rounding, as a function may give slightly less than the distance to the envelope. */
	private static void assertDistances(double[] expected, List<Item> found, Coordinate p, DistanceToItem<Item> distance) {
		for (int i = 0; i < found.size(); i++) {
			assertEquals(expected[i], distance.distance(p, found.get(i)), 1e-12 * expected[i]);
		}
	}

	/** The nearest envelope need not hold the nearest object. */
	@Test
	public void testDistanceToGeometry() {
		LineSegment diagonal = new LineSegment(0, 0, 10, 10), small = new LineSegment(12, 1, 13, 1);
		MQRTree<LineSegment> tree = MQRTree.build(List.of(diagonal, small), s -> new Envelope(s.p0, s.p1));
		Coordinate p = new Coordinate(9, 1);
		assertEquals(List.of(diagonal), tree.knnSearch(p, 1));
		assertEquals(List.of(small), tree.knnSearch(p, 1, (q, s) -> s.distance(q)));
		assertEquals(List.of(small, diagonal), tree.knnSearch(p, Integer.MAX_VALUE, (q, s) -> s.distance(q)));
	}

	@Test
	public void testDistanceFunctionContract() {
		MQRTree<Double> tree = new MQRTree<>();
		DistanceToItem<Number> distance = (q, x) -> Math.abs(q.x - x.doubleValue()); // of a supertype
		Coordinate origin = new Coordinate(0, 0);
		assertTrue(tree.knnSearch(origin, 3, distance).isEmpty());
		assertThrows(NoSuchElementException.class, tree.nearest(origin, distance)::next);
		for (double x = 1; x <= 100; x++) {
			tree.insert(x, point(x, 0));
		}
		assertTrue(tree.knnSearch(origin, 0, distance).isEmpty());
		assertTrue(tree.knnSearch(origin, -1, distance).isEmpty());
		assertThrows(NullPointerException.class, () -> tree.nearest(origin, null));

		Coordinate reused = new Coordinate(0, 0);
		Iterator<Double> nearest = tree.nearest(reused, distance);
		reused.x = 100;
		assertEquals(1, nearest.next());
		assertEquals(2, nearest.next());
		tree.insert(101.0, point(101, 0));
		assertThrows(ConcurrentModificationException.class, nearest::next);
	}

	@Test
	public void testRangeQueryContract() {
		MQRTree<Double> tree = new MQRTree<>();
		DistanceToItem<Number> distance = (q, x) -> Math.abs(q.x - x.doubleValue());
		Coordinate origin = new Coordinate(0, 0);
		assertTrue(tree.rangeQuery(origin, 5, distance).isEmpty());
		assertThrows(NullPointerException.class, () -> tree.rangeQuery(origin, 5, null));
		for (double x = 0; x < 100; x++) {
			tree.insert(x, point(x, 0));
		}
		assertEquals(new HashSet<>(List.of(0.0, 1.0, 2.0)), new HashSet<>(tree.rangeQuery(origin, 2, distance)));
		assertEquals(List.of(0.0), tree.rangeQuery(origin, 0, distance));
		assertTrue(tree.rangeQuery(origin, -1, distance).isEmpty());
		assertTrue(tree.rangeQuery(origin, Double.NaN, distance).isEmpty());
		for (double max : new double[] { 1e200, Double.POSITIVE_INFINITY }) { // the square of either is infinite
			assertEquals(100, tree.rangeQuery(origin, max, distance).size());
		}

		// The envelope is within the distance, but the segment is not.
		LineSegment diagonal = new LineSegment(0, 0, 10, 10);
		MQRTree<LineSegment> segments = MQRTree.build(List.of(diagonal), s -> new Envelope(s.p0, s.p1));
		assertTrue(segments.rangeQuery(new Coordinate(9, 1), 5, (q, s) -> s.distance(q)).isEmpty());
		assertEquals(List.of(diagonal), segments.rangeQuery(new Coordinate(9, 1), 6, (q, s) -> s.distance(q)));
	}

	/** Zeros of either sign are the same place. */
	@Test
	public void testNegativeZero() {
		for (int capacity : new int[] { 1, 16 }) {
			MQRTree<Integer> tree = new MQRTree<>(0, capacity, Split.ADAPTIVE);
			tree.insert(1, point(0.0, -0.0));
			tree.insert(2, point(1, 1));
			tree.insert(3, point(-1, -1));
			assertEquals(List.of(1), tree.search(point(-0.0, 0.0)));
			assertTrue(tree.remove(1, point(-0.0, 0.0)));
			assertEquals(2, tree.size());
		}
	}

	/* =============================== Helpers =============================== */

	/** The structure of the paper: no buckets, and nodes split about the centre of their MBR. */
	private static <T> MQRTree<T> paperTree(double slack) {
		return new MQRTree<>(slack, 1, Split.MBR);
	}

	private static List<Item> items(Bucket b) {
		List<Item> items = new ArrayList<>();
		for (int i = 0; i < b.size; i++) {
			items.add(b.item(i));
		}
		return items;
	}

	/** Squared, as the tree uses: the root of a very small or large distance may be ordered differently. */
	private static double distanceSquared(Envelope e, Coordinate p) {
		double dx = Math.max(0, Math.max(e.getMinX() - p.x, p.x - e.getMaxX()));
		double dy = Math.max(0, Math.max(e.getMinY() - p.y, p.y - e.getMaxY()));
		return dx * dx + dy * dy;
	}

	private static int depth(Entry e) {
		int depth = 0;
		if (e instanceof Node n) {
			for (Entry child : n.children) {
				depth = Math.max(depth, depth(child));
			}
		}
		return depth + 1;
	}

	private static void assertCentroidBounds(List<Item> s, Node n) {
		assertEquals(s.stream().mapToDouble(i -> cx(i.env)).min().getAsDouble(), n.cMinX);
		assertEquals(s.stream().mapToDouble(i -> cx(i.env)).max().getAsDouble(), n.cMaxX);
		assertEquals(s.stream().mapToDouble(i -> cy(i.env)).min().getAsDouble(), n.cMinY);
		assertEquals(s.stream().mapToDouble(i -> cy(i.env)).max().getAsDouble(), n.cMaxY);
	}

	/** Checks a tree against the definition of tree(S), evaluated naively. */
	private static void assertCanonical(List<Item> expected, MQRTree<Item> tree) {
		assertEquals(expected.size(), tree.size());
		if (expected.isEmpty()) {
			assertTrue(tree.isEmpty());
		} else {
			assertCanonical(expected, tree.root);
		}
	}

	private static void assertCanonical(List<Item> s, Entry e) {
		assertNotNull(e);
		assertEquals(s.size(), e.size);
		Envelope mbr = new Envelope();
		s.forEach(i -> mbr.expandToInclude(i.env));
		assertEquals(mbr, new Envelope(e.minX, e.maxX, e.minY, e.maxY));
		if (s.size() == 1) {
			assertEquals(s, items((Bucket) e));
			return;
		}
		if (s.stream().allMatch(i -> cx(i.env) == cx(s.get(0).env) && cy(i.env) == cy(s.get(0).env))) {
			assertEquals(new HashSet<>(s), new HashSet<>(items((Bucket) e)));
			return;
		}
		Node n = (Node) e;
		assertCentroidBounds(s, n);
		List<List<Item>> parts = new ArrayList<>();
		for (int q = 0; q < 5; q++) {
			parts.add(new ArrayList<>());
		}
		s.forEach(i -> parts.get(paperQuadrant(cx(i.env), cy(i.env), cx(mbr), cy(mbr))).add(i));
		for (int q = 0; q < 5; q++) {
			assertTrue(parts.get(q).size() < s.size(), "no progress");
			if (parts.get(q).isEmpty()) {
				assertEquals(null, n.children[q]);
			} else {
				assertCanonical(parts.get(q), n.children[q]);
			}
		}
	}

	/** Checks a tree built with slack, and returns its contents. */
	private static List<Item> assertValid(Entry e, double slack) {
		List<Item> contents = new ArrayList<>();
		if (e instanceof Bucket b) {
			contents.addAll(items(b));
			assertTrue(contents.stream().allMatch(i -> cx(i.env) == b.cx(0) && cy(i.env) == b.cy(0)));
		} else {
			Node n = (Node) e;
			assertTrue(Arrays.stream(n.children).filter(c -> c != null).count() >= 2);
			assertTrue(n.updates < slack * n.size || Math.abs(n.cx() - n.pivotX) <= 2 * slack * (n.maxX - n.minX) && Math.abs(n.cy() - n.pivotY) <= 2 * slack * (n.maxY - n.minY));
			for (int q = 0; q < 5; q++) {
				if (n.children[q] != null) {
					for (Item i : assertValid(n.children[q], slack)) {
						assertEquals(q, paperQuadrant(cx(i.env), cy(i.env), n.pivotX, n.pivotY));
						contents.add(i);
					}
				}
			}
			assertCentroidBounds(contents, n);
		}
		assertEquals(contents.size(), e.size);
		Envelope mbr = new Envelope();
		contents.forEach(i -> mbr.expandToInclude(i.env));
		assertEquals(mbr, new Envelope(e.minX, e.maxX, e.minY, e.maxY));
		return contents;
	}

	/** The table in Fig. 2 of the paper. */
	private static int paperQuadrant(double ax, double ay, double bx, double by) {
		if (ax == bx && ay == by) {
			return MQRTree.EQ;
		}
		if (ax < bx && ay <= by) {
			return MQRTree.SW;
		}
		if (ax <= bx && ay > by) {
			return MQRTree.NW;
		}
		if (ax >= bx && ay < by) {
			return MQRTree.SE;
		}
		return MQRTree.NE;
	}

	private static double cx(Envelope e) {
		return e.getMinX() + e.getMaxX();
	}

	private static double cy(Envelope e) {
		return e.getMinY() + e.getMaxY();
	}

	private static void assertChildren(Entry e, Integer... expected) {
		Entry[] children = ((Node) e).children;
		assertEquals(Arrays.asList(expected),
				Arrays.stream(children).map(c -> c == null ? null : ((Bucket) c).items[0]).collect(Collectors.toList()));
	}

	private static void assertNoOverlap(Entry e) {
		if (!(e instanceof Node n)) {
			return;
		}
		for (int i = 0; i < 5; i++) {
			for (int j = i + 1; j < 5; j++) {
				Entry a = n.children[i], b = n.children[j];
				if (a != null && b != null) {
					assertFalse(new Envelope(a.minX, a.maxX, a.minY, a.maxY).intersects(new Envelope(b.minX, b.maxX, b.minY, b.maxY)));
				}
			}
			if (n.children[i] != null) {
				assertNoOverlap(n.children[i]);
			}
		}
	}
}
