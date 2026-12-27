import type { CallTree, TreeNode } from '../api/types'

// The backend sends a flat array with parent indices. Here we reorganize it into a CSR
// (Compressed Sparse Row) child index: childList[childStart[i] .. childStart[i+1]) holds
// the children of node i. Compared to attaching a number[] to each node, this avoids
// allocating 50,000 array objects for 50,000 nodes and makes both indexing and traversal
// much faster.
//
// No TreeNode objects are kept inside the index; everything is stored in columnar typed
// arrays with strings deduplicated into lookup tables. There are two reasons for this:
//
//  1. Typed arrays can be transferred back from the Worker to the main thread with zero
//     copy via postMessage's transfer list. Keeping TreeNode[] would force a structured
//     clone of 100,000 objects, erasing the time saved off the main thread.
//  2. Method names, signatures, and class names repeat heavily across a call tree -- the
//     same method appears along dozens of paths. After interning, 100,000 nodes typically
//     leave only a few hundred to a few thousand distinct strings, making the transfer
//     back to the main thread nearly instantaneous.
//
// To read a single node's full fields, call node() below. It materializes an object on
// demand; a viewport only renders a few dozen rows at a time, so the overhead is negligible.

export interface TreeIndex {
  /** Number of nodes */
  count: number
  /** Parent node index; -1 indicates a root */
  parent: Int32Array
  depth: Int32Array
  total: Float64Array
  self: Float64Array
  calls: Float64Array
  childStart: Int32Array
  childList: Int32Array
  roots: Int32Array
  totalWeight: number
  names: string[]
  nameId: Int32Array
  sigs: string[]
  sigId: Int32Array
  clss: string[]
  clsId: Int32Array
}

/** Reconstructs a node's fields into its original shape for UI rendering. */
export function node(idx: TreeIndex, i: number): TreeNode | null {
  if (i < 0 || i >= idx.count) return null
  return {
    id: i,
    parent: idx.parent[i],
    name: idx.names[idx.nameId[i]],
    sig: idx.sigs[idx.sigId[i]],
    cls: idx.clss[idx.clsId[i]],
    total: idx.total[i],
    self: idx.self[i],
    count: idx.calls[i],
  }
}

/** Returns whether this node has children (used to decide whether to render an expand chevron). */
export function hasChildren(idx: TreeIndex, i: number): boolean {
  return idx.childStart[i + 1] > idx.childStart[i]
}

/** Number of direct children */
export function childCount(idx: TreeIndex, i: number): number {
  return idx.childStart[i + 1] - idx.childStart[i]
}

/** Buffers to transfer back to the main thread with zero copy */
export function treeTransferables(idx: TreeIndex): Transferable[] {
  return [
    idx.parent.buffer,
    idx.depth.buffer,
    idx.total.buffer,
    idx.self.buffer,
    idx.calls.buffer,
    idx.childStart.buffer,
    idx.childList.buffer,
    idx.roots.buffer,
    idx.nameId.buffer,
    idx.sigId.buffer,
    idx.clsId.buffer,
  ]
}

/**
 * String interning: keeps only one copy of each distinct string and stores its table index on nodes.
 *
 * Checks against the previous string before looking up the map. Adjacent nodes in a call tree
 * frequently share the same name (the same method appearing consecutively across paths), so
 * this fast-path hit skips a hash lookup -- a measurable win at 100,000 nodes.
 */
class Interner {
  readonly table: string[] = []
  private readonly seen = new Map<string, number>()
  private last = '\0'
  private lastId = -1

  id(s: string | undefined): number {
    const key = s ?? ''
    if (key === this.last) return this.lastId
    let v = this.seen.get(key)
    if (v === undefined) {
      v = this.table.length
      this.table.push(key)
      this.seen.set(key, v)
    }
    this.last = key
    this.lastId = v
    return v
  }
}

/** Use in-place insertion sort up to this child count; fall back to built-in sort above it */
const SMALL_GROUP = 24

/**
 * Sorts childList[s..e) in descending order of total time.
 *
 * Most nodes have only a few children, where in-place insertion sort is fastest and avoids
 * allocating a temporary array per node (100,000 temporary arrays would be expensive on its own).
 * Only the few nodes with many children copy out to the built-in sort.
 *
 * Both paths are stable: built-in sort is stable, and insertion sort uses strict `<` so equal-weight
 * children keep their relative order. Both paths therefore produce identical ordering.
 */
function sortChildren(childList: Int32Array, total: Float64Array, s: number, e: number) {
  const n = e - s
  if (n < 2) return
  if (n <= SMALL_GROUP) {
    for (let i = s + 1; i < e; i++) {
      const v = childList[i]
      const w = total[v]
      let j = i - 1
      while (j >= s && total[childList[j]] < w) {
        childList[j + 1] = childList[j]
        j--
      }
      childList[j + 1] = v
    }
    return
  }
  const seg = Array.from(childList.subarray(s, e))
  seg.sort((a, b) => total[b] - total[a])
  for (let k = 0; k < seg.length; k++) childList[s + k] = seg[k]
}

export function buildTreeIndex(tree: CallTree): TreeIndex {
  const nodes = tree.nodes
  const n = nodes.length
  const counts = new Int32Array(n)
  const rootList: number[] = []

  const parent = new Int32Array(n)
  const total = new Float64Array(n)
  const self = new Float64Array(n)
  const calls = new Float64Array(n)
  const nameId = new Int32Array(n)
  const sigId = new Int32Array(n)
  const clsId = new Int32Array(n)
  const nameIn = new Interner()
  const sigIn = new Interner()
  const clsIn = new Interner()

  for (let i = 0; i < n; i++) {
    const x = nodes[i]
    const p = x.parent
    parent[i] = p
    total[i] = x.total
    self[i] = x.self
    calls[i] = x.count
    nameId[i] = nameIn.id(x.name)
    sigId[i] = sigIn.id(x.sig)
    clsId[i] = clsIn.id(x.cls)
    if (p < 0) rootList.push(i)
    else counts[p]++
  }

  const childStart = new Int32Array(n + 1)
  for (let i = 0; i < n; i++) childStart[i + 1] = childStart[i] + counts[i]

  const cursor = childStart.slice(0, n)
  const childList = new Int32Array(childStart[n])
  for (let i = 0; i < n; i++) {
    const p = parent[i]
    if (p >= 0) childList[cursor[p]++] = i
  }

  // Sort each node's children by total time descending so the hottest branch appears first on expand
  for (let i = 0; i < n; i++) {
    sortChildren(childList, total, childStart[i], childStart[i + 1])
  }

  // Parents always precede children in the input, so a single forward pass computes depths
  const depth = new Int32Array(n)
  for (let i = 0; i < n; i++) {
    const p = parent[i]
    depth[i] = p < 0 ? 0 : depth[p] + 1
  }

  rootList.sort((a, b) => total[b] - total[a])
  const roots = Int32Array.from(rootList)

  return {
    count: n,
    parent,
    depth,
    total,
    self,
    calls,
    childStart,
    childList,
    roots,
    totalWeight: tree.totalWeight || (roots.length ? total[roots[0]] : 0),
    names: nameIn.table,
    nameId,
    sigs: sigIn.table,
    sigId,
    clss: clsIn.table,
    clsId,
  }
}

export interface FlatRows {
  ids: Int32Array
  depths: Int32Array
  count: number
}

/** Flattens the current expansion state into a 1D visible row list for indexed virtual scrolling */
export function flattenVisible(idx: TreeIndex, expanded: Set<number>): FlatRows {
  const n = idx.count
  const ids = new Int32Array(n)
  const depths = new Int32Array(n)
  let count = 0

  const stack: number[] = []
  const stackDepth: number[] = []
  for (let i = idx.roots.length - 1; i >= 0; i--) {
    stack.push(idx.roots[i])
    stackDepth.push(0)
  }

  while (stack.length) {
    const id = stack.pop()!
    const d = stackDepth.pop()!
    ids[count] = id
    depths[count] = d
    count++
    if (expanded.has(id)) {
      const s = idx.childStart[id]
      const e = idx.childStart[id + 1]
      // Push in reverse order so popping yields the original sorted order
      for (let k = e - 1; k >= s; k--) {
        stack.push(idx.childList[k])
        stackDepth.push(d + 1)
      }
    }
  }
  return { ids, depths, count }
}

/** Expands along the hottest child at each level so primary cost paths are immediately visible */
export function expandHotPath(idx: TreeIndex, expanded: Set<number>, maxDepth = 30): Set<number> {
  const next = new Set(expanded)
  for (const root of idx.roots) {
    let cur = root
    for (let d = 0; d < maxDepth; d++) {
      const s = idx.childStart[cur]
      const e = idx.childStart[cur + 1]
      if (e <= s) break
      next.add(cur)
      cur = idx.childList[s] // Already sorted by total descending; the first child is the hottest
    }
  }
  return next
}

/** Expands all ancestors of a node for locating a target row */
export function expandAncestors(idx: TreeIndex, id: number, expanded: Set<number>): Set<number> {
  const next = new Set(expanded)
  let cur = id >= 0 && id < idx.count ? idx.parent[id] : -1
  while (cur >= 0) {
    next.add(cur)
    cur = idx.parent[cur]
  }
  return next
}
