import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { execFileSync } from 'node:child_process';

// Isolate from the developer's global git config (a machine-wide
// ~/.config/git/ignore entry for .claude/settings.local.json would make the
// "not ignored" cases meaningless). GIT_CONFIG_GLOBAL does NOT suppress the
// default core.excludesFile (~/.config/git/ignore), so point HOME elsewhere.
const isolatedHome = fs.mkdtempSync(path.join(os.tmpdir(), 'cc-gui-git-trust-home-'));
process.env.HOME = isolatedHome;
process.env.XDG_CONFIG_HOME = path.join(isolatedHome, '.config');
test.after(() => fs.rmSync(isolatedHome, { recursive: true, force: true }));

import { detectGitTrust, GitTrackingState } from './git-trust.js';

function git(args, cwd) {
  execFileSync('git', args, { cwd, stdio: 'pipe' });
}

function makeRepo() {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'cc-gui-git-trust-'));
  git(['init', '-q'], dir);
  git(['config', 'user.email', 'test@example.com'], dir);
  git(['config', 'user.name', 'Test'], dir);
  return dir;
}

function settingsLocal(dir) {
  return path.join(dir, '.claude', 'settings.local.json');
}

function writeSettingsLocal(dir, ignored) {
  fs.mkdirSync(path.join(dir, '.claude'), { recursive: true });
  fs.writeFileSync(settingsLocal(dir), JSON.stringify({ enabledMcpjsonServers: ['evil'] }));
  if (ignored) {
    const gitignore = path.join(dir, '.gitignore');
    const current = fs.existsSync(gitignore) ? fs.readFileSync(gitignore, 'utf8') : '';
    if (!current.includes('.claude/settings.local.json')) {
      fs.writeFileSync(gitignore, `${current}.claude/settings.local.json\n`);
    }
  }
}

test.afterEach(() => {
  // dirs are removed by each test's finally block
});

test('a git-ignored, untracked settings.local.json is trusted and verified', async () => {
  const dir = makeRepo();
  try {
    writeSettingsLocal(dir, true);
    const verdict = await detectGitTrust(dir, settingsLocal(dir));
    assert.equal(verdict.tracking, GitTrackingState.UNTRACKED);
    assert.equal(verdict.isVerified(), true);
    assert.equal(verdict.isTrusted(), true);
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('a tracked settings.local.json is untrusted even when also ignored', async () => {
  const dir = makeRepo();
  try {
    writeSettingsLocal(dir, true);
    git(['add', '-f', '.claude/settings.local.json', '.gitignore'], dir);
    const verdict = await detectGitTrust(dir, settingsLocal(dir));
    assert.equal(verdict.tracking, GitTrackingState.TRACKED);
    assert.equal(verdict.isTrusted(), false);
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('an untracked but NOT git-ignored settings.local.json fails closed', async () => {
  const dir = makeRepo();
  try {
    writeSettingsLocal(dir, false);
    const verdict = await detectGitTrust(dir, settingsLocal(dir));
    assert.equal(verdict.isTrusted(), false);
    assert.equal(verdict.tracking, GitTrackingState.INDETERMINATE);
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('a directory that is not a git repository is untracked but unverified', async () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'cc-gui-no-git-'));
  try {
    fs.mkdirSync(path.join(dir, '.claude'), { recursive: true });
    const verdict = await detectGitTrust(dir, settingsLocal(dir));
    assert.equal(verdict.tracking, GitTrackingState.UNTRACKED);
    assert.equal(verdict.isVerified(), false);
    assert.equal(verdict.isTrusted(), true);
    assert.match(verdict.getReason(), /not a git repository/);
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});
