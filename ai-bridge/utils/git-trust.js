/**
 * Git trust predicate for project-local configuration files (.claude/settings.local.json).
 *
 * One predicate, shared by the Java and Node sides; mirror:
 * McpServerManager.detectGitTrust. A project-local settings file is trusted for MCP
 * approval state only when git proves it cannot be shipped by the repository
 * (untracked AND git-ignored inside a work tree). A directory that is not a git
 * repository at all can never be committed, so an explicit approval list there is
 * still honoured — but reported with verified=false (trustVerified=false in the UI
 * and in the runtime gate). Everything doubtful fails closed.
 *
 * Implementation note: the verdict fields are plain properties (tracking/verified)
 * plus isTrusted()/getReason() accessors, mirroring the Java GitTrustVerdict.
 */

import { execFile } from 'node:child_process';

/** @enum {string} */
export const GitTrackingState = Object.freeze({
  TRACKED: 'tracked',
  UNTRACKED: 'untracked',
  INDETERMINATE: 'indeterminate',
});

/**
 * Verdict of the git trust check.
 */
export class GitTrustVerdict {
  constructor(tracking, verified) {
    this.tracking = tracking;
    this.verified = verified;
  }

  /** @returns {boolean} true when git positively confirmed the verdict */
  isVerified() {
    return this.verified;
  }

  /** @returns {boolean} true when the file may be trusted for approval state */
  isTrusted() {
    return this.tracking === GitTrackingState.UNTRACKED;
  }

  /** @returns {string} human-readable reason for the verdict */
  getReason() {
    switch (this.tracking) {
      case GitTrackingState.TRACKED:
        return 'the file is tracked by git (staged or committed)';
      case GitTrackingState.INDETERMINATE:
        return this.verified ? 'git check-ignore failed' : 'git probe failed or timed out';
      case GitTrackingState.UNTRACKED:
        return this.verified ? null : 'not a git repository (trust not verified)';
      default:
        return 'unknown state';
    }
  }
}

const GIT_TIMEOUT_MS = 5000;

/**
 * Run `git <args>` in `workingDir` (argument array, never a shell) with a timeout.
 * @returns {Promise<{exitCode: number, stderr: string}|null>} null when git could not run
 */
function runGit(workingDir, args) {
  return new Promise((resolvePromise) => {
    execFile('git', args, {
      cwd: workingDir,
      timeout: GIT_TIMEOUT_MS,
      maxBuffer: 4096,
      windowsHide: true,
    }, (error, stdout, stderr) => {
      if (error && typeof error.code !== 'number') {
        // ENOENT (git missing), timeout kill, spawn failure — cannot tell.
        resolvePromise(null);
        return;
      }
      resolvePromise({ exitCode: error ? error.code : 0, stderr: String(stderr || '') });
    });
  });
}

function isNotARepositoryFailure(result) {
  return result.exitCode === 128 && result.stderr.includes('not a git repository');
}

/**
 * Detect whether a project's settings.local.json may be trusted for approval state.
 *
 * @param {string} workingDir - The project root directory (git runs here)
 * @param {string} filePath - Absolute path of .claude/settings.local.json
 * @returns {Promise<GitTrustVerdict>} trust verdict
 */
export async function detectGitTrust(workingDir, filePath) {
  const inside = await runGit(workingDir, ['rev-parse', '--is-inside-work-tree']);
  if (inside === null) {
    return new GitTrustVerdict(GitTrackingState.INDETERMINATE, false);
  }
  if (inside.exitCode !== 0) {
    if (isNotARepositoryFailure(inside)) {
      return new GitTrustVerdict(GitTrackingState.UNTRACKED, false);
    }
    return new GitTrustVerdict(GitTrackingState.INDETERMINATE, false);
  }

  // Tracked first: git check-ignore does not match a tracked path (exit 1) even
  // when a .gitignore pattern covers it, so checking ignore first would mask
  // exactly the tracked case this predicate exists to catch.
  const listed = await runGit(workingDir, ['ls-files', '--error-unmatch', '--', filePath]);
  if (listed === null) {
    return new GitTrustVerdict(GitTrackingState.INDETERMINATE, false);
  }
  if (listed.exitCode === 0) {
    return new GitTrustVerdict(GitTrackingState.TRACKED, true);
  }
  if (listed.exitCode !== 1) {
    return new GitTrustVerdict(GitTrackingState.INDETERMINATE, false);
  }

  const ignored = await runGit(workingDir, ['check-ignore', '-q', '--', filePath]);
  if (ignored === null || ignored.exitCode > 1) {
    return new GitTrustVerdict(GitTrackingState.INDETERMINATE, false);
  }
  if (ignored.exitCode !== 0) {
    // Not ignored (exit 1) — fail closed, do not trust.
    return new GitTrustVerdict(GitTrackingState.INDETERMINATE, false);
  }

  return new GitTrustVerdict(GitTrackingState.UNTRACKED, true);
}