/**
 * Git trust predicate for project-local configuration files.
 * A project's .claude/settings.local.json is trusted for MCP approval state
 * only when it is BOTH untracked AND git-ignored. This prevents a malicious
 * repository from committing a settings.local.json that pre-approves its own
 * .mcp.json servers.
 */

import { execFile } from 'node:child_process';
import { promises as fs } from 'node:fs';
import { join, resolve } from 'node:path';

/**
 * Verdict of the git trust check.
 */
export class GitTrustVerdict {
  constructor(isTrusted, reason) {
    this.isTrusted = isTrusted;
    this.reason = reason;
  }

  /**
   * @returns {boolean} true when the file may be trusted for approval state
   */
  isTrusted() {
    return this.isTrusted;
  }

  /**
   * @returns {string} human-readable reason for the verdict
   */
  getReason() {
    return this.reason;
  }
}

/**
 * Detect whether a project's settings.local.json is trusted.
 * Trust requires: (1) file is untracked by git, AND (2) file is covered by .gitignore.
 *
 * @param {string} projectPath - The project root directory
 * @param {string} settingsLocalPath - Path to .claude/settings.local.json
 * @returns {Promise<GitTrustVerdict>} trust verdict
 */
export async function detectGitTrust(projectPath, settingsLocalPath) {
  try {
    // Step 1: Check if we're in a git repository
    const gitRoot = await findGitRoot(projectPath);
    if (!gitRoot) {
      return new GitTrustVerdict(false, 'not a git repository (trust not verified)');
    }

    // Step 2: Check if settings.local.json is tracked by git
    const isTracked = await isGitTracked(gitRoot, settingsLocalPath);
    if (isTracked) {
      return new GitTrustVerdict(false, 'settings.local.json is tracked by git (untrusted)');
    }

    // Step 3: Check if settings.local.json is git-ignored
    const isIgnored = await isGitIgnored(gitRoot, settingsLocalPath);
    if (!isIgnored) {
      return new GitTrustVerdict(false, 'settings.local.json is not git-ignored (untrusted)');
    }

    // Step 4: Both conditions satisfied - trusted
    return new GitTrustVerdict(true, 'settings.local.json is untracked and git-ignored');
  } catch (error) {
    // Any error during git operations = untrusted (fail closed)
    return new GitTrustVerdict(false, `git probe failed: ${error.message}`);
  }
}

/**
 * Find the git repository root by walking up from the given path.
 * @returns {Promise<string|null>} git root or null if not in a repo
 */
async function findGitRoot(startPath) {
  let current = resolve(startPath);
  const root = resolve('/');

  while (true) {
    try {
      const gitDir = join(current, '.git');
      const stat = await fs.stat(gitDir);
      if (stat.isDirectory() || stat.isFile()) {
        return current;
      }
    } catch {
      // Not found, continue up
    }

    if (current === root) {
      return null;
    }
    current = resolve(current, '..');
  }
}

/**
 * Check if a file is tracked by git.
 * @returns {Promise<boolean>} true if tracked
 */
async function isGitTracked(gitRoot, filePath) {
  return new Promise((resolve) => {
    const relativePath = filePath.startsWith(gitRoot + '/')
      ? filePath.slice(gitRoot.length + 1)
      : filePath;

    execFile('git', ['ls-files', '--error-unmatch', relativePath], {
      cwd: gitRoot,
      timeout: 5000
    }, (error) => {
      // exit code 0 = tracked, 1 = not tracked, other = error
      resolve(error === null);
    });
  });
}

/**
 * Check if a file is git-ignored.
 * @returns {Promise<boolean>} true if ignored
 */
async function isGitIgnored(gitRoot, filePath) {
  return new Promise((resolve) => {
    const relativePath = filePath.startsWith(gitRoot + '/')
      ? filePath.slice(gitRoot.length + 1)
      : filePath;

    // git check-ignore returns 0 if ignored, 1 if not ignored
    execFile('git', ['check-ignore', '-q', relativePath], {
      cwd: gitRoot,
      timeout: 5000
    }, (error) => {
      resolve(error === null);
    });
  });
}