import { availableParallelism } from 'node:os';
import { defineConfig } from 'vitest/config';

// By default Vitest starts a Node process for nearly every core. On a laptop with
// 22 threads that is one per spec file, which can use up memory before some of them start.
export default defineConfig({
  test: {
    maxWorkers: Math.max(1, Math.min(4, availableParallelism() - 1)),
  },
});
