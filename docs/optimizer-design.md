# Optimizer design

## Statistics

Per partition and column, the catalog holds an `ndv` value, the number of distinct values in that column. It is counted with a `HashSet` whenever COPY or DELETE writes a partition.

Both statements write partitions through the same code, so DELETE needs no extra work. Each NDV is logged when it is created, on the min/max line of its column and partition, with the partition's row count (lecture 11, slide 9):

```
StorageEngine - table=orders partition=3 column=o_custname min=Anna max=Dan rows=1000 ndv=997
```

An exact `HashSet` is enough at course scale. At a billion rows it would need memory for every distinct value. There we would store a HyperLogLog sketch per column and partition: a few KB with about 1% error, and sketches merge exactly, which would also remove the weakness of the merge rule below.

## Where they live and how they merge

The `NDV ` lives in `catalog.json` next to the min/max statistics. The table NDV is the maximum from all of the partitions as the lower bound. We prefer this over the sum of all NDV's as its simpler and safer choice. A too low NDV makes the planner overestimate. The table has at least as many distinct values as the its largest partition. The limitation is that this approach can undershoot the real distinct values when partitions hold many differnet values (for instance unique IDs).

The rule is `long tableNdv(List<Long> partitionNdvs)`. Partitions without an NDV are skipped (see roll forward).

## Roll forward and roll back

Lecture 5's rule: every release reads what its predecessor and its successor wrote. A new catalog field ships first, and the code that writes it follows in the next release.

- **Roll forward.** A catalog written by v0.10 has no `ndv`. A missing NDV means unknown, never 0. It stays unknown until DELETE rewrites the partition, or the table is created and copied again.
- **Roll back.** From v0.11 on, the catalog reader ignores unknown fields and logs each one at `INFO`, for example `catalog unknown field=ndv table=orders`. A later release can add a field and still roll back to v0.11. If the older release then commits, it writes the catalog without the field, and those partitions fall back as described below.
- **v0.10.1.** v0.10 rejects unknown fields, so it cannot read a catalog written by v0.11. We shipped v0.10.1 before v0.11: it is v0.10 with one change, a catalog reader that ignores unknown fields. A rollback from v0.11 goes to v0.10.1. This is the rule's first step, done as a patch release because v0.10 had already shipped.

## The estimator

Pure functions over catalog numbers. No data file is opened. A result is rounded to the nearest whole number, and it is never 0 unless the input was empty, because a zero makes a plan look free (lecture 11, slide 17).

| Estimate | Formula | Source |
|---|---|---|
| Base table | sum of the rows of the partitions that survive pruning | lecture 11, slide 11; exact |
| Equality filter `col = x` | \|R\| / ndv(col) | lecture 11, slide 11; Selinger et al. 1979 (F = 1/ICARD); uniformity |
| Range filter `col < x`, `col > x` | \|R\| / 3 | Selinger et al. 1979, the "magic constant"; PostgreSQL still uses 0.3333 |
| Several filters on one table | product of the selectivities | lecture 11, slide 22; independence |
| Equi-join `R.a = S.b` | \|R\| · \|S\| / max(ndv(R.a), ndv(S.b)) | lecture 11, slide 13; Selinger et al. 1979 (F = 1/max(ICARD1, ICARD2)); containment and uniformity |

Selinger interpolates a range filter from min/max when the column is numeric. We use 1/3 for every type: one rule, and `STRING` has no interpolation.

**NDV of an input.** A filtered table and an intermediate result have no statistics of their own:

- A column's NDV is the NDV of the base table it came from (lecture 11, slide 18). Filters change the row count, not the NDV.
- The NDV is capped at the input's estimated rows, because a column cannot hold more distinct values than rows. Lecture 11's text says filters do not change NDVs (slide 18), but its examples cap: `o_custname` 4 → 2 after a filter to 2 rows (slide 16), `c_name` → 10 (slide 20), `p_name` 2 → 1 and `ct_city` 3 → 1 (slide 30). We follow the examples, so our estimates match the lecture's numbers.

**Fallback for a missing NDV.** Lecture 11's code divides by `max(ndv, 1)` to avoid a division by zero (slide 17). We do not use that guard for a missing NDV: an NDV of 1 makes an equality filter keep every row and a join with both NDVs missing a cross product. If no partition of the table has an NDV for the column:

- `LONG`: min(rows, max − min + 1), from the merged min/max. Whole numbers cannot have more distinct values than their range. This is lecture 5's fallback to min/max (slide 48).
- `STRING` and `DOUBLE`: unknown. An equality filter keeps |R| / 10, Selinger's default when no index can answer. A join divides by the larger known NDV, and by 10 if neither side is known, as in Selinger.

Each NDV the planner uses is logged with its source. `source=catalog` is a real NDV at `DEBUG`. `source=range` and `source=selinger` are fallbacks at `INFO`, so the ingested log finds them by level. `missing=` counts the partitions without an NDV:

```
Estimator - table=orders column=o_custname ndv=4 source=catalog partitions=1 missing=0
Estimator - table=customers column=c_city ndv=unknown source=selinger partitions=1 missing=1
```

`INFO` is our second exception to lecture 1's "only debug and error", after the Exercise 8 retry: expected, not a failure, but worth seeing.

## The heuristic

Greedy, smallest intermediate result first: the course baseline (lecture 11, slide 29). It is Fegaras' Greedy Operator Ordering (1998), restricted to left-deep plans.

1. Estimate every table after pruning and its filters.
2. Among all join predicates, start with the one whose estimated output is smallest.
3. Repeat: among the tables connected by a predicate to the tables joined so far, add the one whose estimated output is smallest.
4. Build side: the input with the smaller estimate builds, the larger one probes. This gives a zig-zag tree (lecture 11, slide 38).

Ties go to the table that comes first in the `FROM` list, and on the build side to the tables joined so far, as in week 10. Every candidate checked gets a log line:

```
JoinOrder - plan=customers;cities table=orders join=o_custname=c_name estRows=2
```

With at most four tables, full search or dynamic programming would also be cheap: 8 left-deep plans for our chain. We still use greedy. It is short, testable, and each choice can be read in the log. Leis et al. (2015) found that bad plans come from bad estimates rather than from the search, and all search strategies use the same estimates. Greedy is not optimal in general: a small first join can force a large second one. Week 12's benchmark will show if this happens to us.

**Cross-product guardrail.** The planner adds only tables connected by a predicate to the tables joined so far. It never picks a cross product while a connected choice exists. If no table is connected, the join graph is disconnected and the query is rejected. A table with a second predicate to the tables joined so far is rejected with week 10's message.

## Modes and output

- `-j optimized`, the default: the order above.
- `-j syntax`: week 10's plan exactly. `FROM`-list order, the intermediate result always builds, week 10's errors. To force an order, write the `FROM` list in that order.

Estimates are computed in both modes, so a forced plan also logs `estRows`. Under `-j optimized`, a final projection restores the `FROM`-list column order, so `SELECT *` does not depend on the plan. Each join logs its estimate next to its actual counts in `close()`, and the statement summary names the order and the mode:

```
HashJoinOperator - tables=customers;cities estRows=1 rowsBuild=1 keys=1 rowsProbe=4 rowsOut=2
Executor - statement=SELECT table=orders;customers;products;cities joinOrder=customers;cities;orders;products mode=optimized ...
```

`table=` stays in `FROM`-list order, because `scripts/experiment.py` parses it.

## Sources

- P. Griffiths Selinger et al. Access Path Selection in a Relational Database Management System. SIGMOD 1979.
- L. Fegaras. A New Heuristic for Optimizing Large Queries. DEXA 1998.
- V. Leis et al. How Good Are Query Optimizers, Really? PVLDB 9(3), 2015.
- P. Flajolet et al. HyperLogLog: the analysis of a near-optimal cardinality estimation algorithm. AofA 2007.
