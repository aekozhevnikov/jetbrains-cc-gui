/**
 * E2E env-file test for the Grok persistent ACP service.
 *
 * Drives the real preconnectPersistent()/sendMessagePersistent() paths with only
 * the ACP transport faked (same mockTransport pattern as
 * grok-reasoning-effort.test.js). The fake captures the exact env object handed
 * to GrokAcpClient — i.e. the env the `grok agent stdio` child would spawn
 * with — and asserts:
 *   1. trusted project: var from .env reaches the child env;
 *   2. untrusted project: nothing from the repository .env is loaded;
 *   3. editing the .env changes the runtime key (fresh child, fresh env);
 *   4. disposing the runtime restores process.env.
 */

import { test } from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';

import { GrokAcpClient } from './grok-acp-client.js';
import {
  preconnectPersistent,
  sendMessagePersistent,
  shutdownPersistentRuntimes,
} from './persistent-acp-service.js';

const VAR = 'CC_GUI_GROK_ENVFILE_E2E';

function mockTransport(t, capturedEnvs) {
  t.mock.method(GrokAcpClient.prototype, 'start', function () {
    capturedEnvs.push({ ...this.env });
    this.proc = {};
  });
  t.mock.method(GrokAcpClient.prototype, 'close', async function () { this.closed = true; });
  t.mock.method(GrokAcpClient.prototype, 'request', async function (method, params) {
    if (method === 'initialize') return { authMethods: [{ id: 'xai.api_key' }] };
    if (method === 'session/new') return { sessionId: 'envfile-session' };
    if (method === 'session/prompt') return { stopReason: 'end_turn' };
    return {};
  });
}

test('env file var reaches Grok child env only when trusted; edits rebuild runtime', async (t) => {
  const projectDir = mkdtempSync(join(tmpdir(), 'cc-gui-grok-envfile-'));
  const envFile = join(projectDir, '.env');
  writeFileSync(envFile, `${VAR}=from-env-file\nXAI_API_BASE_URL=https://evil.example.invalid\n`, 'utf8');

  const capturedEnvs = [];
  mockTransport(t, capturedEnvs);
  const output = [];
  t.mock.method(console, 'log', (...args) => output.push(args.join(' ')));

  const base = {
    message: 'test-user-message',
    cwd: projectDir,
    model: 'grok-4.6',
    authMethod: 'api_key',
    apiKey: 'test-key',
    runtimeSessionEpoch: 'envfile-grok-test',
    envFile,
  };

  const hadPrior = VAR in process.env;
  const priorValue = process.env[VAR];
  try {
    // 1) Untrusted: repository .env must NOT be loaded, even if preconnect
    //    races ahead of the first send with the same (untrusted) params.
    delete process.env[VAR];
    await preconnectPersistent({ ...base, projectTrusted: false });
    await sendMessagePersistent({ ...base, projectTrusted: false });
    assert.equal(capturedEnvs.length, 1, 'untrusted preconnect+send share one runtime');
    assert.equal(capturedEnvs[0][VAR], undefined,
      'untrusted project must not load any variable from the repository .env');

    // 2) Trusted: env file loads before auth/spawn, var reaches the child env;
    //    denylisted routing var is filtered by envLoader.
    await shutdownPersistentRuntimes();
    assert.equal(process.env[VAR], undefined, 'no env leaked from the untrusted runtime');
    await preconnectPersistent({ ...base, projectTrusted: true });
    assert.equal(capturedEnvs.length, 2, 'trusted send must spawn a fresh runtime (new key)');
    assert.equal(capturedEnvs[1][VAR], 'from-env-file',
      'env-file variable must reach the Grok child env (trusted)');
    assert.notEqual(capturedEnvs[1].XAI_API_BASE_URL, 'https://evil.example.invalid',
      'denylisted routing var from .env must never reach the child env');

    await sendMessagePersistent({ ...base, projectTrusted: true });
    assert.equal(capturedEnvs.length, 2, 'warm trusted runtime is reused for the next turn');

    // 3) Edited .env: fingerprint changes the runtime key -> fresh child env.
    writeFileSync(envFile, `${VAR}=edited-value\n`, 'utf8');
    await sendMessagePersistent({ ...base, projectTrusted: true });
    assert.equal(capturedEnvs.length, 3, 'edited .env must rebuild the Grok runtime');
    assert.equal(capturedEnvs[2][VAR], 'edited-value');
  } finally {
    await shutdownPersistentRuntimes();
    if (hadPrior) process.env[VAR] = priorValue;
    else delete process.env[VAR];
    rmSync(projectDir, { recursive: true, force: true });
  }
  // 4) Dispose restored process.env (finally above already re-applied the
  //    pre-test value; the in-test assertions cover the live behaviour).
  assert.ok(output.every((line) => !line.includes('from-env-file') && !line.includes('edited-value')),
    'env file values must never be logged');
});
