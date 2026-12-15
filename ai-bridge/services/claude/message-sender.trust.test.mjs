import './testing/cli-login-home.js';
import test from 'node:test';
import assert from 'node:assert/strict';

import { __testing } from './message-sender.js';

const base = {
  workingDirectory: process.cwd(),
  permissionMode: 'default',
  sdkModelName: 'claude-sonnet-4-6',
  streamingEnabled: false,
  systemPromptAppend: '',
  preToolUseHook: async () => ({ continue: true }),
  sdkStderrLines: [],
};

test('the per-process sender loads project settings only for a trusted project', () => {
  assert.deepEqual(__testing.buildQueryOptions({ ...base, projectTrusted: true }).settingSources, ['user', 'project', 'local']);
  assert.deepEqual(__testing.buildQueryOptions({ ...base, projectTrusted: false }).settingSources, ['user']);
  assert.deepEqual(__testing.buildQueryOptions({ ...base }).settingSources, ['user']);
});

test('per-process SDK options never carry envFile/projectTrusted bridge keys', () => {
  const opts = __testing.buildQueryOptions({ ...base, projectTrusted: true, envFile: '/tmp/proj/.env' });
  assert.equal('envFile' in opts, false);
  assert.equal('envFileFingerprint' in opts, false);
  assert.equal('projectTrusted' in opts, false);
  const optsUntrusted = __testing.buildQueryOptions({ ...base, projectTrusted: false, envFile: '/tmp/proj/.env' });
  assert.equal('envFile' in optsUntrusted, false);
  assert.equal('projectTrusted' in optsUntrusted, false);
});
