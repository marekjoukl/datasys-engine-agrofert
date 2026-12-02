import random
import sys
from pathlib import Path

SEED = 42
CUSTOMERS = 1_000
CITIES = 100
PER_CUSTOMER = 100


def generate(out):
    out.mkdir(parents=True, exist_ok=True)
    rng = random.Random(SEED)
    names = [f"cust{i:04d}" for i in range(CUSTOMERS)]

    with open(out / "customers.csv", "w") as f:
        f.writelines(f"{name},city{i % CITIES:03d}\n" for i, name in enumerate(names))

    keys = names * PER_CUSTOMER
    rng.shuffle(keys)
    with open(out / "orders.csv", "w") as f:
        f.writelines(f"{i},{name},{rng.randint(1, 10)}\n" for i, name in enumerate(keys))

    rng.shuffle(keys)
    with open(out / "shipments.csv", "w") as f:
        f.writelines(f"{i},{name},{rng.randint(1, 500) / 10}\n" for i, name in enumerate(keys))


if __name__ == "__main__":
    generate(Path(sys.argv[1] if len(sys.argv) > 1 else "input"))
