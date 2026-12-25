# MQR-Tree

[🚧WIP]

This repository contains a Java implementation of the **MQR-Tree**, a 2D spatial index structure that improves upon the classic R-tree and 2DR-tree. The MQR-Tree is designed to efficiently manage and query spatial data by reducing overlap, overcoverage, and tree height while maintaining spatial relationships between objects.

If you're familiar with the R-tree, you'll find the MQR-Tree to be a more optimized and efficient alternative.

Amusingly, the "MQ" is never defined by the authors – it _probably_ stands for "Multi-Quadrant".

---

## What is the MQR-Tree?

The MQR-Tree builds on the ideas of the R-tree and 2DR-tree but introduces several key improvements to make spatial queries faster and more efficient.

This section describes the tree of the papers. This implementation departs from it in places; see [Departures from the paper](#departures-from-the-paper).

### Core Features

1. **Two-Dimensional Node Structure**:
   - All nodes in the MQR-Tree have the same two-dimensional structure.
   - Each node contains **5 locations**: 
     - **Northeast (NE)**
     - **Northwest (NW)**
     - **Southwest (SW)**
     - **Southeast (SE)**
     - **Centre (EQ)**
   - Each location can either point to another node (for internal nodes) or contain an object (for leaf nodes).

2. **Dynamic Node Organization**:
   - The MQR-Tree dynamically adjusts the centroids of nodes and the placement of objects based on their spatial relationships.
   - This ensures that objects are always placed in the correct quadrant relative to the node’s centroid, reducing overlap and overcoverage.

3. **Zero Overlap for Point Data**:
   - One of the coolest features of the MQR-Tree is that it achieves **zero overlap** when indexing point data. This means that point queries can be executed without traversing multiple paths in the tree, making them super efficient.

4. **Improved Insertion Strategy**:
   - The MQR-Tree uses a smarter insertion algorithm compared to the R-tree. When inserting a new object, the tree adjusts the node’s MBR (Minimum Bounding Rectangle) and ensures that objects are placed in the correct quadrant.
   - If an object no longer fits in its quadrant after an insertion, it’s re-inserted in the correct location, maintaining the tree’s spatial integrity.

5. **Reduced Overlap and Overcoverage**:
   - Compared to the R-tree, the MQR-Tree significantly reduces overlap and overcoverage of MBRs. This means fewer unnecessary searches and more efficient query performance.

---

## Getting Started

### Example Code

Here’s a quick example of how to use the MQR-Tree to index and query spatial data:

```java
MQRTree<String> tree = new MQRTree<>();
tree.insert("a", new Envelope(0, 10, 0, 10));
tree.insert("b", new Envelope(20, 25, 5, 8));

tree.search(new Envelope(5, 22, 5, 6));       // objects intersecting a region
tree.knnSearch(new Coordinate(12, 4), 1);     // nearest objects, by envelope
tree.nearest(new Coordinate(12, 4));          // iterates over all objects, nearest first
tree.remove("a", new Envelope(0, 10, 0, 10));

// Load many objects at once, into a new or an existing tree:
MQRTree<Geometry> geoms = MQRTree.build(geometries, Geometry::getEnvelopeInternal);
geoms.insertAll(moreGeometries, Geometry::getEnvelopeInternal);
```

If you have all the objects up front, use `build`. For a batch, `insertAll` is much quicker than repeated `insert` if the batch extends the area covered by the tree, and otherwise about as quick. There is no need to sort or shuffle the objects for either.

If you know how many neighbours you need, `knnSearch` is usually quickest. Use `nearest` if you do not, such as to find the nearest object that meets some condition; it visits only as much of the tree as it has to.

### Distance functions

By default, neighbours are ranked by the distance to their envelopes. To rank by something else, such as the exact distance to a geometry, give `knnSearch` or `nearest` a function of the query point and an object. `rangeQuery` takes one too, to find everything within a distance:

```java
MQRTree<LineSegment> segments = MQRTree.build(list, s -> new Envelope(s.p0, s.p1));
segments.knnSearch(new Coordinate(12, 4), 5, (q, s) -> s.distance(q));
segments.nearest(new Coordinate(12, 4), (q, s) -> s.distance(q));
segments.rangeQuery(new Coordinate(12, 4), 2.5, (q, s) -> s.distance(q)); // in no particular order
```

The distance must never be less than the Euclidean distance to the object's envelope, as objects are ruled out by their envelopes; otherwise objects may be missed. Euclidean and Manhattan distances to anything within the envelope qualify. If yours can be less, scale it up: Chebyshev distance qualifies if multiplied by √2, which does not change the ranking. For `rangeQuery`, scale the maximum distance to match.

The function is called at most once per object in each search, and only for objects whose envelopes are near enough to matter.

### Tuning: `slack`

`new MQRTree<>()` is right for most uses. The optional `slack` argument sets how far the tree may drift out of shape before it reorganises itself. It trades insertion speed against query speed, and never changes query results.

Each node splits its objects about a central point, which moves as the area they cover grows. `slack` is how far off-centre the split may become, as a fraction of the size of that area, before the node is reorganised. A node also waits until that fraction of its objects has changed, so that a few outliers coming and going cost little.

| `slack` | Use when |
|---|---|
| `0.1` (default) | Any insertion order. |
| `0.2`–`0.3` | Objects arrive in spatial order (sorted by x, along a route...) and you insert more than you query. |
| `0` | The tree's shape must not depend on insertion order. Avoid for large data arriving in spatial order. |

If objects arrive in random order, `slack` makes little difference. If they arrive in spatial order, it matters a lot. Times for 10,000 points inserted along a diagonal:

| `slack` | per insertion | per query |
|---|---|---|
| `0` | 338 µs | 0.40 µs |
| `0.1` | 2.3 µs | 0.33 µs |
| `0.3` | 1.1 µs | 0.34 µs |

### Structure: `capacity` and `split`

`new MQRTree<>(slack, capacity, split)` gives control over the shape of the tree. None of it changes query results.

`capacity` (default 16) is how many objects may share a leaf, whatever their positions. The paper has one object per leaf, so that two distinct objects justify a node. Packing a few together saves most of the memory and pointer chasing.

`split` is where a node divides its objects. For points all are the same.

| `Split` | Divides about | Suits |
|---|---|---|
| `MBR` | the centre of the objects' MBR, as in the paper | large objects among small ones: it tends to set them apart. But a few enormous ones can drag it into a corner, where it separates little, and nested rectangles sharing a corner make the tree as deep as it is large. |
| `CENTROIDS` | the centre of the box around the objects' centroids | shallow trees, as the size of objects has no influence. But large and small objects are mixed, so queries may visit more. |
| `ADAPTIVE` (default) | as `MBR`, unless that is near a corner of the centroids' box; then as `CENTROIDS` | anything |

---

## Departures from the paper

The core is the paper's: five quadrants, objects placed by centroid, nodes split about a centre. This implementation differs as follows. None of it changes query results.

| | Paper | Here | Why |
|---|---|---|---|
| **Leaves** | One object per location | Up to 16 objects share a leaf, with their coordinates packed into one array ([`capacity`](#structure-capacity-and-split)) | Far fewer nodes to allocate and visit |
| **Where nodes split** | The centre of the MBR | The same, unless that is near a corner of the box around the objects' centroids; then the centre of that box ([`split`](#structure-capacity-and-split)) | A few enormous objects cannot spoil the split for everything else. 20,000 nested rectangles sharing a corner give a depth under 40, not thousands |
| **When nodes are reorganised** | Whenever the centre moves | Once the centre has strayed by 10% *and* 10% of the node's objects have changed ([`slack`](#tuning-slack)) | Sorted input and outliers that come and go stay cheap |
| **How nodes are reorganised** | Misplaced objects are reinserted one by one | Subtrees that still fit are kept, and the other objects are handed out together ([Rebalancing](#rebalancing)) | Reinsertions cannot set off more reinsertions |

Queries also use what the nodes already store:

- **Range search** accepts a whole subtree, untested, if the query contains the box around its objects' centroids. Each object contains its own centroid, so all of them must intersect the query. This is a looser condition than containing their MBR.
- **`knnSearch`** goes depth-first, starting with the quadrant that the point is in, and keeps the best `k` found so far.
- **`nearest`** goes best-first instead, so that it can stop and resume after any object. So does `knnSearch` if given a [distance function](#distance-functions), as that calls the function least.

To get the paper's tree back, use `new MQRTree<>(0, 1, Split.MBR)`: no slack, one object per leaf, and splits about the MBR.

### What it gains

The default tree compared with the paper's nodes (`capacity` 1, `Split.MBR`; both with a `slack` of 0.1), for 50,000 random points, in µs per operation:

| | insert | remove | range search | 10-NN |
|---|---|---|---|---|
| Paper's nodes | 0.72 | 0.91 | 1.13 | 3.50 |
| Default | 0.39 | 0.41 | 0.68 | 1.65 |

It also takes about 52 bytes per object rather than 211. These are from one machine; run `MQRTreeBenchmark` for your own, including a comparison with the JTS indexes.

### What it costs

- `knnSearch` for few neighbours is slower if the point is inside many enormous rectangles, as it starts with the point's own quadrant and those may be anywhere. `nearest` is quicker there.
- With slack, the shape of the tree depends somewhat on the order of updates. Use a slack of 0 if that matters.

---

## Rebalancing

The papers only sketch how to keep the tree valid as objects arrive. `MQRTree` rests on the following.

1. **The tree is a function of its contents.** The paper observes that each object has only one possible location, regardless of insertion order. So the tree for a set of objects can be *defined*: if they are few enough, list them in a leaf; otherwise split them by the quadrant of each object's own centroid about a central point (see [`split`](#structure-capacity-and-split)), and recurse. Rebalancing means restoring that tree.
2. **Objects are placed by their own centroid, never by that of their subtree.** For rectangles, a subtree's MBR may be centred in a different quadrant from everything inside it.
3. **The odd boundary rule matters.** N belongs to NW, E to NE, S to SE and W to SW. This pinwheel guarantees that every split separates something. If N and E both belong to NE, two rectangles that form a cross can never be separated.
4. **Whatever still fits is reused.** If a node's centre moves without changing any child's quadrant, only the centre is updated. Otherwise the largest child to remain in one piece in each quadrant is kept, and the objects of the others are handed out again, together. Reinserting them one by one, as in the paper, can set off further reinsertions at every level.
5. **Splits may be slightly off-centre.** If objects arrive in spatial order, the centre of every node keeps drifting, and the exact tree changes in O(n) places per insertion. [`slack`](#tuning-slack) avoids this; with a slack of 0 the tree is always exactly as defined.

Insertion is cheap on average, but a single insertion may still reorganise much of the tree. The tree is not height-balanced, but it is only ever deep for contrived data: with the default `split`, objects spaced exponentially over hundreds of orders of magnitude, and with `Split.MBR`, thousands of nested rectangles sharing a corner. A depth of several thousand can overflow the stack.

---

## Performance

The papers report that the MQR-Tree outperforms the R-tree in several key areas:

- **Coverage**: The total area covered by all MBRs is reduced.
- **Overcoverage**: The amount of whitespace within MBRs is significantly lower.
- **Overlap**: The MQR-Tree achieves zero overlap for point data, making point queries extremely efficient.
- **Tree Height**: While the MQR-Tree is not strictly height-balanced, its average height is comparable to the R-tree, and the trade-off is worth it for the reduced overlap and overcoverage.

### Compared with the JTS `STRtree`

Both trees bulk-built from 100,000 objects, on one machine. Times are in µs, as `STRtree` / `MQRTree`. Both found the same total number of objects, and neighbours at the same total distance.

| Data | build, per object | small range search | large range search | 1-NN | 10-NN |
|---|---|---|---|---|---|
| Uniform points | 0.84 / 0.29 | 2.6 / 0.9 | 73 / 20 | 6.9 / 0.6 | 12.3 / 1.9 |
| Clustered points | 0.70 / 0.30 | 19.9 / 5.8 | 65 / 16 | 6.2 / 0.6 | 14.2 / 2.0 |
| Segments of tracks | 0.44 / 0.19 | 2.3 / 1.1 | 42 / 27 | 5.0 / 0.7 | 8.8 / 1.9 |
| Rectangles of mixed sizes | 0.63 / 0.33 | 5.8 / 3.2 | 67 / 28 | 15.6 / 2.0 | 23.1 / 5.2 |
| Small rectangles, 0.1% enormous | 0.62 / 0.34 | 12.7 / 2.8 | 80 / 26 | 13.0 / 0.8 | 27.8 / 3.6 |

- **Updates**: an `STRtree` cannot take more objects once built or queried; an `MQRTree` can at any time. If objects are inserted one at a time rather than with `build`, searches are slower than in the table, though mostly still quicker than an `STRtree`'s. The exception was large searches of the tracks, which took about 35% longer.
- **Memory**: 55–58 bytes per object, against 41 for an `STRtree`. But an `STRtree` refers to the envelopes it is given, whereas an `MQRTree` copies their coordinates. `Geometry.getEnvelopeInternal()` returns a new envelope each time, so when indexing geometries the `STRtree` keeps those alive too, at about 48 bytes each (an estimate).
- **Nearest neighbours**: an `STRtree` can rank by any distance, such as the exact distance between geometries, through `ItemDistance`. An `MQRTree` can too, through a [distance function](#distance-functions), but these times are for its search by envelope. Some of the difference in speed is the cost of that generality.

---

## References

- [mqr-tree: A 2-dimensional Spatial Access
Method ](https://www.cs.uleth.ca/~osborn/pubs/JCSE.pdf). Marc Moreau, Wendy Osborn, and Brad Anderson. 

---

## License

This project is licensed under the MIT License. See the [LICENSE](LICENSE) file for details.
