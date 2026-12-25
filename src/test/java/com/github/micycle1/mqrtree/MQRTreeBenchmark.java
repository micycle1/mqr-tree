package com.github.micycle1.mqrtree;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Random;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Envelope;
import org.locationtech.jts.index.quadtree.Quadtree;
import org.locationtech.jts.index.strtree.STRtree;

import com.github.micycle1.mqrtree.MQRTree.Split;

/**
 * Compares {@link MQRTree} with the JTS indexes. Run as a main class; takes
 * about a minute.
 */
public class MQRTreeBenchmark {

	private static final int N = 50_000, QUERIES = 10_000, ROUNDS = 5;
	/** Stop repeating a measurement after this many nanoseconds. */
	private static final long BUDGET = 2_000_000_000L;
	private static long sink;

	public static void main(String[] args) {
		Random r = new Random(1);
		List<Envelope> points = new ArrayList<>(), rects = new ArrayList<>(), queries = new ArrayList<>();
		for (int i = 0; i < N; i++) {
			double x = r.nextDouble() * 1000, y = r.nextDouble() * 1000;
			points.add(new Envelope(x, x, y, y));
			rects.add(new Envelope(x, x + r.nextDouble() * 10, y, y + r.nextDouble() * 10));
		}
		for (int i = 0; i < QUERIES; i++) {
			double x = r.nextDouble() * 1000, y = r.nextDouble() * 1000;
			queries.add(new Envelope(x, x + 10, y, y + 10));
		}
		List<Envelope> sorted = new ArrayList<>(points);
		sorted.sort(Comparator.comparingDouble(Envelope::getMinX));

		run("random points", points, queries);
		run("points sorted by x", sorted, queries);
		run("random rectangles", rects, queries);
	}

	private static void run(String title, List<Envelope> data, List<Envelope> queries) {
		System.out.printf("%n%s (n = %d)%n%-26s %12s %12s %12s %12s%n", title, N, "", "build", "search", "10-nn", "remove");
		System.out.printf("%-26s %12s %12s %12s %12s%n", "", "us/object", "us/query", "us/query", "us/object");

		measureInserts("MQRTree", data, queries, MQRTree::new);
		measureInserts("MQRTree, slack 0", data, queries, () -> new MQRTree<>(0));
		measureInserts("MQRTree, paper's nodes", data, queries, () -> new MQRTree<>(0.1, 1, Split.MBR));
		measure("MQRTree.build", data, queries, d -> MQRTree.<Envelope>build(d, e -> e), MQRTree::search, (t, p) -> t.knnSearch(p, 10),
				null);
		measure("JTS Quadtree", data, queries, d -> {
			Quadtree t = new Quadtree();
			d.forEach(e -> t.insert(e, e));
			return t;
		}, (t, q) -> { // returns candidates only
			List<Envelope> found = new ArrayList<>();
			t.query(q, o -> {
				if (((Envelope) o).intersects(q)) {
					found.add((Envelope) o);
				}
			});
			return found;
		}, null, t -> data.forEach(e -> t.remove(e, e)));
		measure("JTS STRtree (static)", data, queries, d -> {
			STRtree t = new STRtree();
			d.forEach(e -> t.insert(e, e));
			t.build();
			return t;
		}, (t, q) -> t.query(q), null, null);
	}

	private static void measureInserts(String name, List<Envelope> data, List<Envelope> queries, Supplier<MQRTree<Envelope>> tree) {
		measure(name, data, queries, d -> {
			MQRTree<Envelope> t = tree.get();
			d.forEach(e -> t.insert(e, e));
			return t;
		}, MQRTree::search, (t, p) -> t.knnSearch(p, 10), t -> data.forEach(e -> t.remove(e, e)));
	}

	private interface Query<I, Q> {
		List<?> run(I index, Q query);
	}

	/** Prints the fastest of several rounds. */
	private static <I> void measure(String name, List<Envelope> data, List<Envelope> queries, Function<List<Envelope>, I> build, Query<I, Envelope> search,
			Query<I, Coordinate> knn, Consumer<I> removeAll) {
		double[] best = { 1e9, 1e9, 1e9, 1e9 };
		long found = 0;
		long start = System.nanoTime();
		for (int round = 0; round < ROUNDS && System.nanoTime() - start < BUDGET; round++) {
			long t0 = System.nanoTime();
			I index = build.apply(data);
			long t1 = System.nanoTime();
			found = 0;
			for (Envelope q : queries) {
				found += search.run(index, q).size();
			}
			long t2 = System.nanoTime();
			best[0] = Math.min(best[0], (t1 - t0) / 1e3 / data.size());
			best[1] = Math.min(best[1], (t2 - t1) / 1e3 / queries.size());
			if (knn != null) {
				for (Envelope q : queries) {
					sink += knn.run(index, q.centre()).size();
				}
				best[2] = Math.min(best[2], (System.nanoTime() - t2) / 1e3 / queries.size());
			}
			if (removeAll != null) {
				long t3 = System.nanoTime();
				removeAll.accept(index);
				best[3] = Math.min(best[3], (System.nanoTime() - t3) / 1e3 / data.size());
			}
		}
		System.out.printf("%-26s %12.2f %12.2f %12s %12s   (%d found)%n", name, best[0], best[1], knn == null ? "-" : String.format("%.2f", best[2]),
				removeAll == null ? "-" : String.format("%.2f", best[3]), found);
	}
}
