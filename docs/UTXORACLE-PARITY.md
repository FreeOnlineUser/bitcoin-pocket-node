# UTXOracle Kotlin port: parity with Python v9.1

Pocket Node's price comes from a Kotlin port of [UTXOracle](https://github.com/Unbesteveable/UTXOracle) v9.1 by @SteveSimple. This page records the test that shows the port gives the same answers as the original Python, and how to run it yourself.

## Result

Tested on 144 real blocks (heights 937,665 to 937,808), 66,647 filtered transaction outputs:

| Algorithm step | Python | Kotlin |
|---|---|---|
| Step 9, rough price estimate | $67,981 | $67,981 |
| Step 10, filtered output count | 59,274 | 59,274 |
| Step 11, final price | $68,170 | $68,170 |

The three checkpoints match exactly.

## How the test works

Both implementations are given the same input and compared at three points.

1. `tests/gen_vectors.py` fetches 144 blocks from a Bitcoin node over RPC and applies the Python filtering (Step 6: coinbase removal, witness size checks, same-day transaction detection, OP_RETURN filtering). It then runs Steps 5 to 11 in Python and saves the filtered outputs with the prices it got.
2. `UTXOracleParityTest.kt` reads those outputs, runs Steps 5 to 11 in Kotlin, and asserts the rough price, the output count and the final price are equal to the Python ones.

So the test covers the core of the algorithm: building the histogram, sliding the stencil, the rough estimate, removing micro round amounts, and the iterative search for the centre. The block filtering in Step 6 is done by the Python script for both sides, so it is not part of what this test compares.

## Run it

The vectors from the run above are in the repo, so the test runs as is:

```bash
./gradlew testPublicReleaseUnitTest --tests "com.pocketnode.oracle.UTXOracleParityTest"
```

To make fresh vectors from your own node (it needs RPC access and the last 144 blocks):

```bash
cd tests
python3 gen_vectors.py --rpcuser YOUR_USER --rpcpass YOUR_PASS --rpcport 8332
cp oracle_test_vectors.json ../app/src/test/resources/
```

The numbers will differ from the table, since they come from different blocks. What matters is that the test still passes.

## What the app shows

The parity test is about the algorithm. What the app displays also follows the UTXOracle licence, which does not allow prices from the mempool or from blocks with fewer than six confirmations. The released app has no live price, its "Recent" figure is taken from six blocks ending six confirmations deep, and the 144 block figure is named the UTXOracle Block Window Price.

## Files

- Kotlin implementation: [`app/src/main/java/com/pocketnode/oracle/UTXOracle.kt`](../app/src/main/java/com/pocketnode/oracle/UTXOracle.kt)
- Parity test: [`app/src/test/java/com/pocketnode/oracle/UTXOracleParityTest.kt`](../app/src/test/java/com/pocketnode/oracle/UTXOracleParityTest.kt)
- Vector generator: [`tests/gen_vectors.py`](../tests/gen_vectors.py)
- Licence: [`LICENSES/UTXORACLE-LICENSE.md`](../LICENSES/UTXORACLE-LICENSE.md) (UTXOracle License v1.0)

UTXOracle is created by @SteveSimple. A talk explaining how it works: https://www.youtube.com/watch?v=LZgyVMFYo1U
