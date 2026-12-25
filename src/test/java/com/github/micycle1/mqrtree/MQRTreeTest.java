package com.github.micycle1.mqrtree;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Envelope;

import com.github.micycle1.mqrtree.MQRTree.Entry;
import com.github.micycle1.mqrtree.MQRTree.Leaf;
import com.github.micycle1.mqrtree.MQRTree.Node;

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
			MQRTree<Item> tree = new MQRTree<>(0);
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
			MQRTree<Item> tree = new MQRTree<>(slack);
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
		assertCanonical(items, MQRTree.build(items, Item::env));
		for (int order = 0; order < 3; order++) {
			if (order == 1) {
				items.sort((a, b) -> Double.compare(a.env.getMinX(), b.env.getMinX()));
			} else if (order == 2) {
				Collections.shuffle(items, r);
			}
			MQRTree<Item> tree = new MQRTree<>(0);
			items.forEach(i -> tree.insert(i, i.env));
			assertCanonical(items, tree);
		}
	}

	@ParameterizedTest
	@EnumSource
	public void testQueriesMatchBruteForce(Data data) {
		assertQueriesMatchBruteForce(data, new MQRTree<>(0));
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
			MQRTree<Item> tree = new MQRTree<>(slack);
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
		MQRTree<String> tree = new MQRTree<>(0);
		tree.insert("horizontal", new Envelope(0, 10, 6, 8));
		tree.insert("vertical", new Envelope(6, 8, 0, 10));
		assertEquals(2, tree.search(new Envelope(0, 10, 0, 10)).size());
	}

	/** The example of section 3.5 and Fig. 10 of the paper. */
	@Test
	public void testPaperExample() {
		MQRTree<Integer> tree = new MQRTree<>(0);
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
		Node<Integer> root = (Node<Integer>) tree.root;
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
		assertThrows(IllegalArgumentException.class, () -> tree.insert("a", new Envelope()));
		assertThrows(IllegalArgumentException.class, () -> tree.insert("a", point(Double.NaN, 0)));
		tree.insert("a", point(0, 0));
		assertFalse(tree.remove("a", point(1, 0)));
		assertFalse(tree.remove("b", point(0, 0)));
		assertEquals(List.of("a"), tree.knnSearch(new Coordinate(9, 9), 3));

		// A failed batch leaves the tree as it was.
		assertThrows(IllegalArgumentException.class, () -> tree.insertAll(List.of("b", "c"), s -> s.equals("b") ? point(1, 1) : new Envelope()));
		assertEquals(List.of("a"), tree.search(new Envelope(-9, 9, -9, 9)));
	}

	/* =============================== Helpers =============================== */

	/** Checks a tree against the definition of tree(S), evaluated naively. */
	private static void assertCanonical(List<Item> expected, MQRTree<Item> tree) {
		assertEquals(expected.size(), tree.size());
		if (expected.isEmpty()) {
			assertTrue(tree.isEmpty());
		} else {
			assertCanonical(expected, tree.root);
		}
	}

	private static void assertCanonical(List<Item> s, Entry<Item> e) {
		assertNotNull(e);
		assertEquals(s.size(), e.size());
		Envelope mbr = new Envelope();
		s.forEach(i -> mbr.expandToInclude(i.env));
		assertEquals(mbr, new Envelope(e.minX, e.maxX, e.minY, e.maxY));
		if (s.size() == 1) {
			assertEquals(s.get(0), ((Leaf<Item>) e).obj);
			return;
		}
		Node<Item> n = (Node<Item>) e;
		assertEquals(s.stream().mapToDouble(i -> cx(i.env)).min().getAsDouble(), n.cMinX());
		assertEquals(s.stream().mapToDouble(i -> cx(i.env)).max().getAsDouble(), n.cMaxX());
		assertEquals(s.stream().mapToDouble(i -> cy(i.env)).min().getAsDouble(), n.cMinY());
		assertEquals(s.stream().mapToDouble(i -> cy(i.env)).max().getAsDouble(), n.cMaxY());
		if (s.stream().allMatch(i -> cx(i.env) == cx(s.get(0).env) && cy(i.env) == cy(s.get(0).env))) {
			assertEquals(new HashSet<>(s), n.bucket.stream().map(l -> l.obj).collect(Collectors.toSet()));
			return;
		}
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
	private static List<Item> assertValid(Entry<Item> e, double slack) {
		if (e instanceof Leaf<Item> leaf) {
			return List.of(leaf.obj);
		}
		Node<Item> n = (Node<Item>) e;
		assertFalse(n.isDirty());
		List<Item> contents = new ArrayList<>();
		if (n.bucket != null) {
			n.bucket.forEach(l -> contents.add(l.obj));
			assertTrue(contents.size() >= 2);
			assertTrue(contents.stream().allMatch(i -> cx(i.env) == n.cMinX() && cy(i.env) == n.cMinY()));
		} else {
			assertTrue(Arrays.stream(n.children).filter(c -> c != null).count() >= 2);
			assertTrue(Math.abs(n.cx() - n.pivotX) <= 2 * slack * (n.maxX - n.minX));
			assertTrue(Math.abs(n.cy() - n.pivotY) <= 2 * slack * (n.maxY - n.minY));
			for (int q = 0; q < 5; q++) {
				if (n.children[q] != null) {
					for (Item i : assertValid(n.children[q], slack)) {
						assertEquals(q, paperQuadrant(cx(i.env), cy(i.env), n.pivotX, n.pivotY));
						contents.add(i);
					}
				}
			}
		}
		assertEquals(contents.size(), n.size());
		Envelope mbr = new Envelope();
		contents.forEach(i -> mbr.expandToInclude(i.env));
		assertEquals(mbr, new Envelope(n.minX, n.maxX, n.minY, n.maxY));
		assertEquals(contents.stream().mapToDouble(i -> cx(i.env)).min().getAsDouble(), n.cMinX());
		assertEquals(contents.stream().mapToDouble(i -> cx(i.env)).max().getAsDouble(), n.cMaxX());
		assertEquals(contents.stream().mapToDouble(i -> cy(i.env)).min().getAsDouble(), n.cMinY());
		assertEquals(contents.stream().mapToDouble(i -> cy(i.env)).max().getAsDouble(), n.cMaxY());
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

	private static void assertChildren(Entry<Integer> e, Integer... expected) {
		Entry<Integer>[] children = ((Node<Integer>) e).children;
		assertEquals(Arrays.asList(expected),
				Arrays.stream(children).map(c -> c == null ? null : ((Leaf<Integer>) c).obj).collect(Collectors.toList()));
	}

	private static void assertNoOverlap(Entry<Item> e) {
		if (!(e instanceof Node<Item> n) || n.children == null) {
			return;
		}
		for (int i = 0; i < 5; i++) {
			for (int j = i + 1; j < 5; j++) {
				Entry<Item> a = n.children[i], b = n.children[j];
				if (a != null && b != null) {
					assertFalse(b.intersects(new Envelope(a.minX, a.maxX, a.minY, a.maxY)));
				}
			}
			if (n.children[i] != null) {
				assertNoOverlap(n.children[i]);
			}
		}
	}
}
