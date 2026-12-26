import test from 'node:test';
import assert from 'node:assert/strict';
import { sample } from './results.js';

test('Original ordinals survive arbitrary batch boundaries', async () => {
  for (const n of [0, 1, 10, 11, 19, 20, 21, 1001, 12481]) {
    for (const size of [1, 7, 12, 64, 32768]) {
      const stream = {
        schema: { fields: [{ name: 'title', type: 'text' }] },
        async open() {},
        async *[Symbol.asyncIterator]() {
          for (let offset = 0; offset < n; offset += size) {
            yield { numRows: Math.min(size, n - offset), getChildAt: () => ({ get: (i) => offset + i + 1 }) };
          }
        },
      };
      const result = await sample(stream, { columns: [] }, new AbortController().signal);
      const expected = Array.from({ length: n }, (_, i) => i + 1).filter((i) => i <= 10 || i > n - 10);
      assert.equal(result.count, n);
      assert.deepEqual(
        result.rows.map((row) => row.number),
        expected,
      );
      assert.deepEqual(
        result.rows.map((row) => row.values[0].value),
        expected,
      );
    }
  }
});
