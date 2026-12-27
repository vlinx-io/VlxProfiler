# Parallelizing Heap Analysis

Created: 2026-09-02 22:05

Updated: 2026-12-27 17:14

Summary: **Dominator tree and class histogram computation now partition work across CPU cores, producing bit-identical results to single-threaded execution with zero increase in peak working-array memory.** On a 10-core Apple Silicon (M-series, 24 GB RAM) synthetic heap with 8 million objects and 24 million edges, full dominator tree construction dropped from 3,652 ms to 1,737 ms (tree-shaped heap) and from 3,503 ms to 1,090 ms (chain-shaped heap), with zero extra bytes in peak live working arrays.

Spill-to-disk mode (over 10 million objects, where working arrays are backed by disk files) remains single-threaded; see "Why Spill-to-Disk Is Not Parallelized" below.

## Configuration

Parallelism is controlled by the system property `vlx.engine.parallelism`, defaulting to `Runtime.availableProcessors()`.

```
java -Dvlx.engine.parallelism=4 ...   # up to 4 threads
java -Dvlx.engine.parallelism=1 ...   # pure single-threaded fallback (spawns no worker threads)
```

When set to `1`, execution takes the original pre-parallelization code path: no worker threads are created, and every loop runs directly on the calling thread. This is genuine single-threaded execution rather than "parallelism of 1," so anytime you suspect a parallelization bug, setting `-Dvlx.engine.parallelism=1` gives an exact reference run.

Ranges smaller than 65,536 elements are not partitioned and run single-threaded. Spawning/dispatching a worker takes tens of microseconds, while each loop iteration takes only a few nanoseconds; 65,536 elements take several hundred microseconds, keeping dispatch overhead to a single-digit percentage.

## Which Phases Were Parallelized

Dominator tree construction has eight phases, timed individually by `DominatorTree.phaseReport()`. Baseline measurements before parallelization (8M objects, 24M edges, tree skeleton, in-heap working arrays, warmed run, 1-minute load 3.4):

| Phase | Single-threaded | Share | Parallelized? |
|---|---:|---:|---|
| Collect GC roots | 0 ms | — | No, negligible |
| Compact outgoing edges | 130 ms | 4% | Yes |
| Depth-first traversal (DFS) | 867 ms | 29% | **No, see below** |
| Postorder numbering | 24 ms | 1% | No, negligible |
| Build predecessor table | 588 ms | 20% | Yes |
| CHK iteration | 1202 ms | 40% | Yes |
| Remap to object IDs | 25 ms | 1% | Yes |
| Retained sizes | 150 ms | 5% | First & last passes yes; middle pass no |
| **Total** | **2989 ms** | | |

Why four phases were not parallelized:

**Depth-first traversal cannot be cleanly partitioned.** It is inherently sequential: which node is visited next depends on where the previous step went. We tested replacing it with a parallelizable breadth-first traversal (BFS), which proved counterproductive; see "Tried and Rejected" at the end.

**Postorder numbering and GC root collection are too small.** Together they represent 1% of runtime, and parallelizing postorder numbering would require atomic bitmap operations to save only a few milliseconds.

**The second pass of retained-size accumulation is order-dependent.** It propagates each node's subtree retained size to its immediate dominator in ascending postorder, requiring every dominated child to finish before its dominator is processed. Both the first pass (initializing shallow sizes) and the final pass (scattering results back by object ID) are parallelized.

## How Each Phase Is Partitioned

**Compact outgoing edges**: Each partition first counts how many edges survive in its slice, a prefix sum determines each partition's starting offset in the compacted array, and then each partition writes its slice. Counting first is necessary because a slice's write offset depends on how many edges survived in all preceding slices. Once offsets are known, write ranges are disjoint, and each slice writes objects in ascending ID order with edges in original order—producing an array identical to the single-threaded output.

**Build predecessor table**: Partitioned by source object. Because write slots are determined by the target object, threads can collide on the same target; both in-degree counting and slot reservation therefore use atomic fetch-and-increment (`IntVector.getAndIncrementAtomic`). A side effect is that a node's predecessors may appear in different order from run to run. This does not affect correctness: the only operation CHK performs on predecessors is computing their lowest common dominator (`intersect`), which is commutative and associative.

**CHK iteration**: Partitioned into contiguous ranges of postorder indices, one worker per range, with a barrier at the end of each pass. This is the reverse-postorder scan and was the largest single-threaded phase.

**Remap to object IDs, plus first and last passes of retained sizes**: Each slot is written once with disjoint indices per partition, so slices are split directly.

## Why Parallel CHK Iteration Remains Correct

Cooper-Harvey-Kennedy (CHK) is a fixed-point iteration: it repeatedly updates each node's immediate dominator to the lowest common dominator of its predecessors' current dominators until a full pass produces no changes. The fixed point is unique and equals the true dominator tree. Single-threaded CHK scans in reverse postorder because that order converges fastest, not because correctness depends on it.

**Correctness**: A barrier separates every pass, so writes from pass *k* are visible to all threads at the start of pass *k+1*. If a pass modifies zero slots, no thread wrote anything during that pass; therefore every read observed the complete, consistent state from the barrier, proving the fixed point holds on the true state. Whether a thread observes a sibling thread's fresh write or an older value within a pass does not invalidate this: seeing an older value merely defers that slot's update to the next pass, which marks the pass as modified and forces another iteration.

**Guaranteed termination**: A slot's value is allowed to move only strictly upward (written only when the new dominator is closer to the root than the current value). Because upward movement is bounded by the super-root, every slot can change only a finite number of times, guaranteeing finite passes. On the single-threaded path this monotonicity holds unconditionally, so the single-threaded code remains untouched.

**Extra safeguard**: While `intersect` climbs current dominator links, it may encounter a slot still marked "undefined" (written by another thread but not yet visible). When that happens, it skips that predecessor for the current pass, letting the next pass revisit it. If a value ever attempts to move downward—which should be theoretically impossible—execution falls back to single-threaded mode to finish the remaining passes. This fallback has never been triggered, but keeping it prevents silent corruption.

**Cost is 1 to 2 extra passes**: Because partitions only see each other's updates reliably after the pass barrier, convergence takes slightly more passes—3 passes single-threaded vs. 4–5 passes in parallel. Each pass is much faster, so net wall time improves substantially.

**Consequently, `iterationPasses()` is not comparable between single-threaded and parallel runs.** It measures process, not result. `DominatorTreeStorageConsistencyTest` compares spill-to-disk against in-heap execution and pins both sides to parallelism `1` so pass counts match deterministically.

## Why Spill-to-Disk Is Not Parallelized

The spill-to-disk implementation (`PagedIntVector`, etc.) maintains a shared page cache and a cached "last accessed page." Two threads reading concurrently would race on page evictions. Supporting concurrency would require locking on page lookups—trading away the random-access savings of paged storage and violating the lock-free hot-path discipline.

The rule is therefore: **analyses exceeding the spill threshold (default 10 million objects) remain single-threaded, with memory usage identical byte-for-byte to pre-parallelization behavior.** The `spill` subcommand of `tools/EngineParallelCheck.java` enforces this rule in every integration verification run.

The same applies to class histograms: when the dominator tree is spilled to disk, `DominatorTree.retainedSize()` acquires an internal lock, so multiple threads contending on it would run slower; class histogram computation falls back to single-threaded mode in that case as well.

## Peak Memory

The easiest mistake in parallelization is giving each thread its own copy of working arrays. We avoided that: every working array still exists as a single shared instance, with threads writing to disjoint index ranges.

**How this is enforced**: `WorkArrays.peakArrayBytes()` tracks the maximum combined byte size of simultaneously live working arrays. That number depends solely on the snapshot and options—it is completely deterministic across runs—so the automated check requires single-threaded and parallel runs to produce the **exact same value**. Any phase that accidentally allocates an extra array fails the check immediately.

Process resident set size (RSS) is measured separately. Because RSS varies by hundreds of megabytes across runs depending on GC timing, page cache, and competing processes, the check enforces an upper ratio cap of `1.25` rather than exact equality. Measured ratios on 2M objects were `1.02` and `0.99`; 8M-object observations appear in the tables below.

Parallel execution adds only three small allocations, all independent of object count: worker thread stacks (~1 MB each, reclaimed when done), per-thread class histogram accumulators (`24 × classCount` bytes per thread, with thread count capped at a 32 MB budget), and tiny per-partition summary arrays (length equal to partition count).

## Benchmark Numbers

Machine: 10-core Apple Silicon (M-series), 24 GB RAM, macOS 26.5.1, OpenJDK 21.0.10.
Workloads: two synthetic heap snapshots with 8 million objects and 24 million reference edges each:

- **tree**: 8-ary tree skeleton (object `i` references `8i+1` through `8i+8`) plus local cross edges; very shallow depth.
- **chain**: one long end-to-end chain plus uniformly random cross edges; extreme depth and zero locality on random edges.

These two graph shapes have opposite traversal-order preferences; testing only one produces misleading conclusions. Real heaps fall somewhere in between.

Other workloads were active on the machine during benchmarking (1-minute load 8–15). Each measurement therefore reports the **fastest of three runs for both single-threaded and parallel within the same round**, isolating the algorithm from transient machine contention. Absolute times drift with load, while speedup ratios stay stable.

### Per-Phase Latency (8M Objects, In-Heap, Best of 3)

`tree` shape (1-minute load 13–15):

| Phase | Single-threaded | Parallel (10) | Speedup |
|---|---:|---:|---:|
| Collect GC roots | 0 ms | 0 ms | — |
| Compact outgoing edges | 180 ms | 51 ms | 3.5× |
| Depth-first traversal | 649 ms | 610 ms | Not parallelized (noise) |
| Postorder numbering | 24 ms | 20 ms | Not parallelized |
| Build predecessor table | 450 ms | 301 ms | 1.5× |
| CHK iteration | 2134 ms | 671 ms | 3.2× |
| Remap to object IDs | 48 ms | 8 ms | 6.0× |
| Retained sizes | 165 ms | 73 ms | 2.3× |
| **Dominator tree total** | **3652 ms** | **1737 ms** | **2.10×** |
| Class histogram | 35 ms | 10 ms | 3.5× |

`chain` shape (1-minute load 11–12):

| Phase | Single-threaded | Parallel (10) | Speedup |
|---|---:|---:|---:|
| Compact outgoing edges | 114 ms | 48 ms | 2.4× |
| Depth-first traversal | 157 ms | 157 ms | Not parallelized |
| Postorder numbering | 21 ms | 17 ms | Not parallelized |
| Build predecessor table | 1560 ms | 491 ms | 3.2× |
| CHK iteration | 1549 ms | 347 ms | 4.5× |
| Remap to object IDs | 26 ms | 4 ms | 6.5× |
| Retained sizes | 72 ms | 26 ms | 2.8× |
| **Dominator tree total** | **3503 ms** | **1090 ms** | **3.21×** |
| Class histogram | 31 ms | 9 ms | 3.4× |

The two shapes have different bottlenecks: `tree` is dominated by CHK iteration, whereas `chain` splits evenly between building the predecessor table and CHK. Because both phases are parallelized, both shapes speed up consistently. DFS is only 4% on `chain` (the chain follows object IDs sequentially with excellent locality) versus 18% on `tree`, where it becomes the largest remaining unparallelized phase.

### Peak Memory

**Peak working-array bytes** (`WorkArrays.peakArrayBytes()`, deterministic and independent of machine state):

| Workload | Single-threaded | Parallel |
|---|---:|---:|
| 8M objects | 352,000,012 bytes | 352,000,012 bytes |
| 2M objects | 88,000,012 bytes | 88,000,012 bytes |

Across parallelism levels from 1 to 16 on both shapes, this number did not change by a single byte. **Parallel execution allocates zero extra working arrays.**

**Peak process RSS** (2M objects, `-Xmx2g`, peak across 3 runs each):

| Workload | Single-threaded | Parallel | Ratio |
|---|---:|---:|---:|
| tree | 318 MB | 323 MB | 1.02 |
| chain | 323 MB | 321 MB | 0.99 |

For 8M objects (`-Xmx8g`), RSS fluctuated between 879 MB and 1,319 MB depending on GC timing, with both single-threaded and parallel runs falling in the same band and no systematic difference. This is why the hard regression check uses peak working-array bytes rather than RSS: RSS noise dwarfs the actual delta.

**Measured overhead**: on 2M objects, parallel execution used 5 MB more RSS (+1.6%) on `tree` and 2 MB less on `chain`—consistent with a handful of thread stacks and small partition arrays, independent of object count.

### Parallelism Scaling Curve

2M objects, best of 7 runs per level (1-minute load 8–12):

| Parallelism | tree | chain |
|---:|---:|---:|
| 1 | 459 ms | 429 ms |
| 2 | 412 ms | 353 ms |
| 3 | 297 ms | 264 ms |
| 4 | 304 ms | 297 ms |
| 5 | 292 ms | 260 ms |
| 6 | 295 ms | 248 ms |
| 8 | 249 ms | 191 ms |
| 10 | 268 ms | 195 ms |
| 12 | 236 ms | 204 ms |
| 16 | 242 ms | 212 ms |

On 8M objects (best of 3, higher load 13–16), the `chain` curve was 4519 / 2913 / 1612 / 1312 / 1196 / 1065 / 1174 / 1137 ms for parallelism 1 / 2 / 4 / 6 / 8 / 10 / 12 / 16.

**Gains saturate around 8–10 threads with no improvement beyond that.** On a 10-core machine, defaulting to `availableProcessors()` lands squarely at the knee of the curve. Flattening past the core count matches the hypothesis that these loops are memory-latency bound—extra threads help by increasing memory-level parallelism (concurrent outstanding cache misses), which stops scaling once all cores are occupied.

## Tried and Rejected: Replacing DFS with BFS

Because DFS accounted for 29% of single-threaded runtime and was the only large unparallelized phase, we experimented with replacing it.

The alternative was breadth-first traversal (BFS): nodes within a level are independent and can be partitioned across threads, synchronizing at each level boundary. Numbering assigned larger numbers to shallower levels. This ordering still satisfies both properties CHK requires: a dominator must appear on every path from the root—including the shortest path—so its level is strictly shallower; and the node that first discovers a vertex is a predecessor with a strictly larger number. Thus the resulting dominator tree is unchanged.

In practice, it was a net loss. The table below used a separate pair of synthetic snapshots (also 8M objects / 24M edges, with slightly different cross-edge distribution—do not compare absolute numbers directly to the tables above, though all four columns are comparable across the row):

| Shape | Single + DFS | Single + BFS | Parallel (10) + BFS | Parallel (10) + DFS |
|---|---:|---:|---:|---:|
| tree | 2989 ms | 912 ms | 484 ms | 1680 ms |
| chain | 4009 ms | 5186 ms | 4868 ms | 1360 ms |

BFS looked dramatically faster on `tree`, but only as an artifact of the graph layout: on an 8-ary tree, BFS order nearly matches object ID order, turning subsequent random accesses into sequential scans. On `chain`, BFS order was dictated by random cross edges, scrambling vertex numbering into a random permutation and destroying locality across every downstream phase—CHK doubled from 4 to 8 passes, and even with 10 threads it finished 21% slower than single-threaded DFS.

**Predictability beats best-case luck.** BFS gave >3× speedup on one shape and a 21% regression versus single-threaded DFS on another, and real heap topologies are unknown in advance. Keeping DFS while parallelizing the other phases delivers reliable speedups across both shapes.

The experimental BFS patch was not merged into the repository.

## Known Limitations

**DFS is not parallelized.** It accounts for 18% of single-threaded runtime on `tree` and 4% on `chain`, making it the largest remaining piece after parallelization (35% of the parallel-10 `tree` runtime). Parallelizing it requires changing traversal order, which carries the regression risk shown above; solving it cleanly would require a heuristic to pick the traversal order without scanning the whole graph first.

**Spill-to-disk analysis is not parallelized.** Snapshots above 10 million objects spill to disk—precisely the scale where speedups matter most. Fixing this requires a concurrent page cache, which was outside the scope of this work.

**No server-wide global parallelism cap.** `DominatorTreeCache.open` has no cross-session concurrency throttle: opening analyses in multiple sessions simultaneously spawns separate worker pools per session. Bounding this requires process-wide queuing or per-session parallelism budgeting (analogous to `PageCacheBudget` for page caches), which is not yet implemented. The current workaround is lowering `vlx.engine.parallelism`.

**`iterationPasses()` is not comparable between single-threaded and parallel execution.** See "Why Parallel CHK Iteration Remains Correct" above. Making it identical would mean giving up parallel CHK, which delivers the largest share of the speedup.

## Verification

- `DominatorTreeParallelConsistencyTest`: runs parallelism levels 1, 2, 3, and 9 on a 600K-object graph and compares immediate dominators and retained sizes for every single object, as well as the top 100 and top-level dominators; repeats on a mixed-strength reference graph across all three reference-strength options; runs the same parallelism level twice consecutively to verify predecessor ordering races do not affect results; compares every class histogram row.
- `DominatorTreeStorageConsistencyTest`: verifies bit-for-bit consistency between spill-to-disk and in-heap modes, with both pinned to parallelism `1`.
- Integration verification suite checks both engine parallelism and single-threaded spill-to-disk enforcement (17 assertions total), implemented in `tools/EngineParallelCheck.java`.
