package com.github.micycle1.mqrtree;

import java.util.ArrayList;
import java.util.List;

import org.locationtech.jts.geom.Envelope;

import com.github.micycle1.mqrtree.MQRTree.Split;

/**
 * tree(S), transcribed from its definition (see {@link MQRTree}) and always
 * built from scratch. It is a test oracle, so it favours being obviously right:
 * it has no updates, no reuse of subtrees and no cached bounds, and shares no
 * logic with MQRTree. The two have in common only the numbering of quadrants, and
 * that centroids are held doubled (min + max), on which rounding depends.
 */
final class ReferenceTree {

	record Item(int id, Envelope env) {
	}

	sealed interface Ref permits Leaf, Normal {
	}

	/** Objects in no particular order. */
	record Leaf(List<Item> items) implements Ref {
	}

	/** Children are indexed by quadrant, and null where a quadrant is empty. */
	record Normal(double pivotX, double pivotY, List<Ref> children) implements Ref {
	}

	private ReferenceTree() {
	}

	/** Returns tree(S), or null if S is empty. */
	static Ref build(List<Item> s, int capacity, Split split) {
		if (s.isEmpty()) {
			return null;
		}
		if (s.size() <= capacity || isConcentric(s)) {
			return new Leaf(List.copyOf(s));
		}
		double[] pivot = pivot(s, split);
		List<Ref> children = new ArrayList<>();
		for (int q = 0; q < 5; q++) {
			List<Item> part = new ArrayList<>();
			for (Item i : s) {
				if (quadrant(cx(i.env()), cy(i.env()), pivot[0], pivot[1]) == q) {
					part.add(i);
				}
			}
			if (part.size() == s.size()) {
				throw new AssertionError("The definition does not terminate for " + s);
			}
			children.add(build(part, capacity, split));
		}
		return new Normal(pivot[0], pivot[1], children);
	}

	static double[] pivot(List<Item> s, Split split) {
		double[] mbrCentre = { cx(mbr(s)), cy(mbr(s)) };
		double[] centroidsCentre = { (minCx(s) + maxCx(s)) / 2, (minCy(s) + maxCy(s)) / 2 };
		return switch (split) {
			case MBR -> mbrCentre;
			case CENTROIDS -> centroidsCentre;
			case ADAPTIVE -> isNearCorner(mbrCentre[0], mbrCentre[1], s, 0.1) ? centroidsCentre : mbrCentre;
		};
	}

	/** Whether a point is in the outermost part of the centroids' bounds, of a given proportion, along both axes. */
	static boolean isNearCorner(double x, double y, List<Item> s, double proportion) {
		double width = maxCx(s) - minCx(s), height = maxCy(s) - minCy(s);
		boolean nearSide = width == 0 || x - minCx(s) < proportion * width || maxCx(s) - x < proportion * width;
		boolean nearTopOrBottom = height == 0 || y - minCy(s) < proportion * height || maxCy(s) - y < proportion * height;
		return nearSide && nearTopOrBottom;
	}

	static boolean isConcentric(List<Item> s) {
		return minCx(s) == maxCx(s) && minCy(s) == maxCy(s);
	}

	/** The placement of A with respect to B, from Fig. 2 of the paper. */
	static int quadrant(double ax, double ay, double bx, double by) {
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

	static Envelope mbr(List<Item> s) {
		Envelope mbr = new Envelope();
		s.forEach(i -> mbr.expandToInclude(i.env()));
		return mbr;
	}

	static double minCx(List<Item> s) {
		return s.stream().mapToDouble(i -> cx(i.env())).min().getAsDouble();
	}

	static double maxCx(List<Item> s) {
		return s.stream().mapToDouble(i -> cx(i.env())).max().getAsDouble();
	}

	static double minCy(List<Item> s) {
		return s.stream().mapToDouble(i -> cy(i.env())).min().getAsDouble();
	}

	static double maxCy(List<Item> s) {
		return s.stream().mapToDouble(i -> cy(i.env())).max().getAsDouble();
	}

	static double cx(Envelope e) {
		return e.getMinX() + e.getMaxX();
	}

	static double cy(Envelope e) {
		return e.getMinY() + e.getMaxY();
	}
}
