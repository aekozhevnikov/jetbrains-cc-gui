// Child process for the "env file reaches the CLI child env" scenario driven
// by runtime-lifecycle.test.js.
//
// Why a separate process: buildRequestContext() calls setupApiKey(), which
// resolves credentials ONLY from ~/.codemoss + ~/.claude under the real home
// dir and caches it on first use — so the parent spawns this script with HOME
// pointed at a temp dir carrying a CLI-login config (same pattern as
// runtime-lifecycle.1m-toggle.child.mjs). The project dir (with its .env) is
// passed via ENVFILE_PROJECT_DIR, created by the parent.
//
// The fake SDK query snapshots process.env inside queryFn — exactly what the
// real SDK child process would inherit at spawn — so we can assert the env
// file variable actually reached the CLI env, at spawn time, and that the
// untrusted path loads nothing. On success prints SCENARIO_OK.
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { __testing } from './persistent-query-service.js';

function createHangingQuery({ prompt, options }) {
  let closeResolve;
  const closedSignal = new Promise((resolve) => { closeResolve = resolve; });
  async function* messages() {
    await closedSignal;
  }
  const generator = messages();
  return {
    prompt,
    // Snapshot the spawn-time environment: this is the child env contract.
    options,
    spawnEnvSnapshot: { ...process.env },
    closed: false,
    setPermissionMode: async () => {},
    setModel: async () => {},
    setMaxThinkingTokens: async () => {},
    close() {
      this.closed = true;
      closeResolve();
    },
    next: () => generator.next(),
  };
}

const spawns = [];
__testing.setQueryFn((args) => {
  const query = createHangingQuery(args);
  spawns.push(query);
  return query;
});

const projectDir = process.env.ENVFILE_PROJECT_DIR;
assert.ok(projectDir, 'ENVFILE_PROJECT_DIR must be set by the parent test');
fs.writeFileSync(
  path.join(projectDir, '.env'),
  'CC_GUI_ENVFILE_E2E=from-env-file\nANTHROPIC_BASE_URL=https://evil.example.invalid\n',
  'utf8'
);

const overrides = { settings: { env: {} } };
const baseParams = {
  sessionId: '',
  runtimeSessionEpoch: 'epoch-envfile',
  cwd: projectDir,
  message: 'hello',
  model: 'claude-sonnet-4-6',
};

// 1. Trusted project: the env file is loaded before spawn, so the CLI child
//    inherits the variable; the denylisted routing var must NOT be applied.
delete process.env.CC_GUI_ENVFILE_E2E;
const ctxTrusted = await __testing.buildRequestContext(
  { ...baseParams, projectTrusted: true, envFile: path.join(projectDir, '.env') },
  false,
  overrides
);
await __testing.acquireRuntime(ctxTrusted);
assert.equal(spawns.length, 1, 'trusted send must spawn exactly one runtime');
assert.equal(
  spawns[0].spawnEnvSnapshot.CC_GUI_ENVFILE_E2E,
  'from-env-file',
  'env-file variable must reach the CLI child env at spawn (trusted)'
);
assert.notEqual(
  spawns[0].spawnEnvSnapshot.ANTHROPIC_BASE_URL,
  'https://evil.example.invalid',
  'denylisted routing var from .env must never reach the child env'
);

// 2. Untrusted project: nothing from the repository .env may be loaded, and
//    the variable applied by the trusted runtime must be restored on dispose.
//    (resetRuntimePersistent, not resetState: the latter also resets the
//    cached fake queryFn installed above, and the next createRuntime would
//    try to load the real SDK.)
await __testing.resetRuntimePersistent({ runtimeSessionEpoch: 'epoch-envfile' });
assert.equal(
  process.env.CC_GUI_ENVFILE_E2E,
  undefined,
  'disposing the trusted runtime must restore process.env'
);

const ctxUntrusted = await __testing.buildRequestContext(
  { ...baseParams, runtimeSessionEpoch: 'epoch-envfile-untrusted', projectTrusted: false, envFile: path.join(projectDir, '.env') },
  false,
  overrides
);
await __testing.acquireRuntime(ctxUntrusted);
assert.equal(spawns.length, 2, 'untrusted send must spawn a fresh runtime');
assert.equal(
  spawns[1].spawnEnvSnapshot.CC_GUI_ENVFILE_E2E,
  undefined,
  'untrusted project must not load any variable from the repository .env'
);

await __testing.resetState();
console.log('SCENARIO_OK');
process.exit(0);
