# Optimizer design

## Statistics

Per partition, the catalog holds `ndv` value that represents the number of distinct values in that column. It is counted with a `HashSet` whenever COPY or DELETE writes a partition.

## Where they live and how they merge

The `NDV ` lives in `catalog.json` next to the min/max statistics. The table NDV is the maximum from all of the partitions as the lower bound. We prefer this over the sum of all NDV's as its simpler and safer choice. A too low NDV makes the planner overestimate. The table has at least as many distinct values as the its largest partition. The limitation is that this approach can undershoot the real distinct values when partitions hold many differnet values (for instance unique IDs).
