package com.github.micycle1.mqrtree;

import java.util.ArrayList;
import java.util.List;

import org.locationtech.jts.geom.Envelope;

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

	sealed interface Ref permits Single, Center, Normal {
	}

	record Single(Item item) implements Ref {
	}

	/** Objects sharing a centroid, in no particular order. */
	record Center(List<Item> items) implements Ref {
	}

	/** Children are indexed by quadrant, and null where a quadrant is empty. */
	record Normal(double pivotX, double pivotY, List<Ref> children) implements Ref {
	}

	private ReferenceTree() {
	}

	/** Returns tree(S), or null if S is empty. */
	static Ref build(List<Item> s) {
		if (s.isEmpty()) {
			return null;
		}
		if (s.size() == 1) {
			return new Single(s.get(0));
		}
		Envelope first = s.get(0).env();
		if (s.stream().allMatch(i -> cx(i.env()) == cx(first) && cy(i.env()) == cy(first))) {
			return new Center(List.copyOf(s));
		}
		Envelope mbr = mbr(s);
		List<Ref> children = new ArrayList<>();
		for (int q = 0; q < 5; q++) {
			List<Item> part = new ArrayList<>();
			for (Item i : s) {
				if (quadrant(cx(i.env()), cy(i.env()), cx(mbr), cy(mbr)) == q) {
					part.add(i);
				}
			}
			if (part.size() == s.size()) {
				throw new AssertionError("The definition does not terminate for " + s);
			}
			children.add(build(part));
		}
		return new Normal(cx(mbr), cy(mbr), children);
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

	static double cx(Envelope e) {
		return e.getMinX() + e.getMaxX();
	}

	static double cy(Envelope e) {
		return e.getMinY() + e.getMaxY();
	}
}
