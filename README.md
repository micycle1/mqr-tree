# MQR-Tree

[🚧WIP]

This repository contains a Java implementation of the **MQR-Tree**, a 2D spatial index structure that improves upon the classic R-tree and 2DR-tree. The MQR-Tree is designed to efficiently manage and query spatial data by reducing overlap, overcoverage, and tree height while maintaining spatial relationships between objects.

If you're familiar with the R-tree, you'll find the MQR-Tree to be a more optimized and efficient alternative.

Amusingly, the "MQ" is never defined by the authors – it _probably_ stands for "Multi-Quadrant".

---

## What is the MQR-Tree?

The MQR-Tree builds on the ideas of the R-tree and 2DR-tree but introduces several key improvements to make spatial queries faster and more efficient.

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
tree.remove("a", new Envelope(0, 10, 0, 10));

// Load many objects at once, into a new or an existing tree:
MQRTree<Geometry> geoms = MQRTree.build(geometries, Geometry::getEnvelopeInternal);
geoms.insertAll(moreGeometries, Geometry::getEnvelopeInternal);
```

If you have all the objects up front, use `build`. For a batch, `insertAll` is much quicker than repeated `insert` if the batch extends the area covered by the tree, and otherwise about as quick. There is no need to sort or shuffle the objects for either.

### Tuning: `slack`

`new MQRTree<>()` is right for most uses. The optional `slack` argument sets how far the tree may drift out of shape before it reorganises itself. It trades insertion speed against query speed, and never changes query results.

Each node splits its objects about the centre of their bounding box, and that centre moves as the box grows. `slack` is how far off-centre the split may become, as a fraction of the box's size, before the node is reorganised.

| `slack` | Use when |
|---|---|
| `0.1` (default) | Any insertion order. |
| `0.2`–`0.3` | Objects arrive in spatial order (sorted by x, along a route...) and you insert more than you query. |
| `0` | The tree's shape must not depend on insertion order, as in the paper. Avoid for large data arriving in spatial order. |

If objects arrive in random order, `slack` makes little difference. If they arrive in spatial order, it matters a lot. Nodes visited for 10,000 points inserted along a diagonal:

| `slack` | per insertion | per query |
|---|---|---|
| `0` | 15,873 | 25.2 |
| `0.1` | 141 | 25.8 |
| `0.3` | 51 | 28.3 |

---

## Rebalancing

The papers only sketch how to keep the tree valid as objects arrive. `MQRTree` rests on the following.

1. **The tree is a function of its contents.** The paper observes that each object has only one possible location, regardless of insertion order. So the tree for a set of objects can be *defined*: split them by the quadrant of each object's own centroid about the centre of their joint MBR, and recurse. Rebalancing means restoring that tree.
2. **Objects are placed by their own centroid, never by that of their subtree.** For rectangles, a subtree's MBR may be centred in a different quadrant from everything inside it.
3. **The odd boundary rule matters.** N belongs to NW, E to NE, S to SE and W to SW. This pinwheel guarantees that every split separates something. If N and E both belong to NE, two rectangles that form a cross can never be separated.
4. **Each node is settled once per update.** Misplaced objects are detached together, and passed down in batches. Reinserting them one by one, as in the paper, can set off further reinsertions at every level.
5. **Splits may be slightly off-centre.** If objects arrive in spatial order, the centre of every node keeps drifting, and the exact tree changes in O(n) places per insertion. [`slack`](#tuning-slack) avoids this; with a slack of 0 the tree is exactly that of the paper.

Insertion is cheap on average, but a single insertion may still reorganise much of the tree. The tree is not height-balanced; in particular, thousands of nested rectangles sharing a corner make it deep enough to overflow the stack.

---

## Performance

The MQR-Tree has been tested and shown to outperform the R-tree in several key areas:

- **Coverage**: The total area covered by all MBRs is reduced.
- **Overcoverage**: The amount of whitespace within MBRs is significantly lower.
- **Overlap**: The MQR-Tree achieves zero overlap for point data, making point queries extremely efficient.
- **Tree Height**: While the MQR-Tree is not strictly height-balanced, its average height is comparable to the R-tree, and the trade-off is worth it for the reduced overlap and overcoverage.

---

## References

- [mqr-tree: A 2-dimensional Spatial Access
Method ](https://www.cs.uleth.ca/~osborn/pubs/JCSE.pdf). Marc Moreau, Wendy Osborn, and Brad Anderson. 

---

## License

This project is licensed under the MIT License. See the [LICENSE](LICENSE) file for details.
