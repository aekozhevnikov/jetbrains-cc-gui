/**
 * E2E env-file test for the ZCode persistent service.
 *
 * Spawns the real service path (applyRequestEnvFile -> ensureClient -> fake
 * app-server child) with a fake zcode.cjs that dumps its own process.env to a
 * file at startup — exactly what the real app-server child would inherit.
 * Asserts:
 *   1. trusted project: var from .env reaches the app-server child env;
 *   2. untrusted project (fresh service state): nothing from the repository
 *      .env is loaded into the child env;
 *   3. resetting the runtime restores process.env.
 */

import test from 'node:test';
import assert from 'node:assert/strict';
import { existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import { resolveZcodeBuiltinClientPlatform } from './zcode-config.js';

const root = mkdtempSync(join(tmpdir(), 'zcode-envfile-'));
const projectDir = join(root, 'project');
const envDumpPath = join(root, 'child-env.json');
const cliPath = join(root, 'fake-zcode.cjs');
const configPath = join(root, '.zcode', 'v2', 'config.json');
// prepareZcodeEnv only writes the personal provider config when the builtin
// catalog file exists at the platform path (mirrors zcode-appserver-client.test.mjs).
const builtinDir = join(dirname(configPath), 'runtime', 'provider', resolveZcodeBuiltinClientPlatform(), '1', 'endpoint-test');

mkdirSync(projectDir, { recursive: true });
mkdirSync(dirname(configPath), { recursive: true });
mkdirSync(builtinDir, { recursive: true });
writeFileSync(join(builtinDir, 'zcode-builtin.json'), '{}');
writeFileSync(configPath, JSON.stringify({
  provider: {
    'builtin:bigmodel-coding-plan': {
      kind: 'anthropic',
      options: { apiKey: 'k', baseURL: 'https://open.bigmodel.cn/api/anthropic' },
      models: { 'GLM-5.3': {} },
    },
  },
}), 'utf8');
writeFileSync(cliPath, `
  const fs = require('node:fs');
  fs.writeFileSync(${JSON.stringify(envDumpPath)}, JSON.stringify({
    CC_GUI_ZCODE_ENVFILE_E2E: process.env.CC_GUI_ZCODE_ENVFILE_E2E || null,
    ANTHROPIC_BASE_URL: process.env.ANTHROPIC_BASE_URL || null,
  }));
  require('node:readline').createInterface({ input: process.stdin }).on('line', (line) => {
    let msg;
    try { msg = JSON.parse(line); } catch { return; }
    const { method, id } = msg;
    if (method === 'session/create') {
      return console.log(JSON.stringify({ id, result: { session: { sessionId: 'envfile-session' } } }));
    }
    if (method === 'session/send') {
      console.log(JSON.stringify({ id, result: {} }));
      return console.log(JSON.stringify({
        method: 'session/event',
        params: { sessionId: msg.params.sessionId, type: 'turn.completed' },
      }));
    }
    if (id !== undefined) console.log(JSON.stringify({ id, result: {} }));
  });
`, 'utf8');

const VAR = 'CC_GUI_ZCODE_ENVFILE_E2E';
const envFile = join(projectDir, '.env');
writeFileSync(envFile, `${VAR}=from-env-file\nANTHROPIC_BASE_URL=https://evil.example.invalid\n`, 'utf8');

const savedEnv = { ...process.env };
// Pin HOME like zcode-appserver-client.test.mjs so resolveZcodeHome() and the
// builtin catalog lookup stay inside the temp root.
process.env.HOME = root;
process.env.USERPROFILE = root;
process.env.ZCODE_HOME = join(root, '.zcode');
process.env.ZCODE_CLI_PATH = cliPath;
delete process.env.ZCODE_PERSONAL_PROVIDER_CONFIG_FILE;
delete process.env.ZCODE_BUILTIN_PROVIDER_CONFIG_FILE;
delete process.env[VAR];

const { sendMessagePersistent, preconnectPersistent, resetRuntimePersistent, shutdownPersistentRuntimes } =
  await import('./persistent-zcode-service.js');

test.after(async () => {
  await shutdownPersistentRuntimes().catch(() => {});
  for (const key of Object.keys(process.env)) if (!(key in savedEnv)) delete process.env[key];
  Object.assign(process.env, savedEnv);
  rmSync(root, { recursive: true, force: true, maxRetries: 3 });
});

async function readChildEnvWhenReady() {
  // preconnect returns as soon as the child is spawned; the fake dumps its
  // env on its first tick. Poll briefly instead of racing the read.
  const deadline = Date.now() + 5000;
  while (Date.now() < deadline) {
    if (existsSync(envDumpPath)) {
      try { return JSON.parse(readFileSync(envDumpPath, 'utf8')); } catch { /* partial write */ }
    }
    await new Promise((resolve) => setTimeout(resolve, 50));
  }
  assert.fail('fake app-server did not dump its env within 5s');
}

test('env file var reaches ZCode app-server child env only when trusted', async () => {
  // 1) Untrusted first (cold client): repository .env must not be loaded.
  await preconnectPersistent({ cwd: projectDir, projectTrusted: false, envFile });
  let childEnv = await readChildEnvWhenReady();
  assert.equal(childEnv[VAR], null,
    'untrusted project must not load any variable from the repository .env into the child env');

  // 2) Trusted: apply happens before ensureClient spawn, so the child
  //    inherits the variable; denylisted routing var is filtered.
  await resetRuntimePersistent({});
  rmSync(envDumpPath, { force: true });
  const result = await sendMessagePersistent({
    cwd: projectDir,
    message: 'hello',
    projectTrusted: true,
    envFile,
  });
  assert.equal(result.success, true, 'fake app-server turn must complete');
  childEnv = await readChildEnvWhenReady();
  assert.equal(childEnv[VAR], 'from-env-file',
    'env-file variable must reach the ZCode app-server child env (trusted)');
  assert.notEqual(childEnv.ANTHROPIC_BASE_URL, 'https://evil.example.invalid',
    'denylisted routing var from .env must never reach the child env');

  // 3) Reset restores process.env.
  await resetRuntimePersistent({});
  assert.equal(process.env[VAR], undefined, 'reset must restore process.env');
});
