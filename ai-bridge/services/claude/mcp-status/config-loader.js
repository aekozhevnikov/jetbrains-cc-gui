/**
 * MCP configuration loader module
 * Provides functionality to read MCP server configuration from ~/.claude.json
 */

import { existsSync } from 'fs';
import { readFile } from 'fs/promises';
import { join, resolve } from 'path';
import { getClaudeJsonPath, getPluginClaudeSettingsPath } from '../../../utils/path-utils.js';
import { log } from './logger.js';
import { detectGitTrust } from '../../utils/git-trust.js';
import { loadEnvFile, applyEnvFileVars } from '../../utils/envLoader.js';

// In-memory cache for project trust status
const projectTrustCache = new Map();

// Fingerprint storage for approved .mcp.json servers (mirrors Java's enabledMcpjsonServerFingerprints)
// Maps serverId -> sha256 fingerprint
const serverFingerprints = new Map();

/**
 * Check if a project is trusted for .mcp.json server execution.
 * Trust requires: (1) IDE trusts the project, AND (2) git confirms .claude/settings.local.json
 * is untracked and git-ignored.
 * @param {string} cwd - Project directory
 * @returns {Promise<boolean>} true if project is trusted
 */
async function isProjectTrusted(cwd) {
  if (!cwd) return false;

  // Check cache first
  const cached = projectTrustCache.get(cwd);
  if (cached !== undefined) return cached;

  if (!cwd) return false;

  try {
    // Step 1: Find git root
    let current = cwd;
    const root = resolve('/');
    let gitRoot = null;

    while (true) {
      try {
        const gitDir = join(current, '.git');
        const { stat } = await import('fs/promises');
        const stat = await stat(join(current, '.git'));
        if (stat.isDirectory() || stat.isFile()) {
          gitRoot = current;
          break;
        }
      } catch {
        // Not found, continue up
      }

      if (current === resolve('/')) break;
      current = resolve(current, '..');
    }

    if (!gitRoot) return false;

    // Check .claude/settings.local.json trust
    const settingsLocalPath = join(gitRoot, '.claude', 'settings.local.json');
    const trustVerdict = await detectGitTrust(gitRoot, settingsLocalPath);
    const trusted = trustVerdict.isTrusted();

    // Cache result
    projectTrustCache.set(cwd, trusted);
    return trusted;
  } catch (error) {
    return false;
  }
}

/**
 * Compute a stable fingerprint for a server configuration.
 * Covers all execution-affecting fields: command, args, cwd, env, headers.
 * @param {Object} serverConfig - Server configuration
 * @returns {string} sha256 fingerprint
 */
async function computeServerFingerprint(serverConfig) {
  const { createHash } = await import('crypto');
  const canonical = JSON.stringify({
    command: serverConfig.command || '',
    args: serverConfig.args || [],
    cwd: serverConfig.cwd || '',
    env: serverConfig.env || {},
    headers: serverConfig.headers || {},
    type: serverConfig.type || 'stdio',
    url: serverConfig.url || ''
  }, Object.keys(serverConfig).sort());
  return createHash('sha256').update(canonical).digest('hex');
}

/**
 * Check if a project-scoped .mcp.json server should be allowed to run.
 * Runtime gate: requires project trust + explicit approval + matching fingerprint.
 * @param {Object} serverConfig - Server configuration with source, approvalStatus, trustVerified
 * @param {boolean} projectTrusted - Whether the IDE trusts the project
 * @returns {Promise<boolean>} True if server should be included in the runtime config
 */
async function isProjectServerAllowed(serverConfig, projectTrusted) {
  // Only applies to project-local servers from .mcp.json
  if (serverConfig.source !== 'project') {
    return true; // Global/Codex servers always allowed
  }

  // 1. Project must be trusted
  if (!projectTrusted) {
    return false;
  }

  // 2. Must be explicitly approved
  if (serverConfig.approvalStatus !== 'approved') {
    return false;
  }

  // 3. Trust must be verified (git-confirmed .claude/settings.local.json)
  if (serverConfig.trustVerified !== true) {
    return false;
  }

  // 4. Fingerprint check
  const fingerprint = serverConfig.fingerprint;
  if (!fingerprint) {
    return false; // No fingerprint means legacy approval, require re-confirmation
  }

  const storedFingerprint = serverFingerprints.get(serverConfig.id);
  if (!storedFingerprint || storedFingerprint !== fingerprint) {
    return false; // Fingerprint mismatch - config changed since approval
  }

  return true;
}

/**
 * Filter servers for runtime: only include project servers that pass the runtime gate.
 * This makes the filtered map authoritative when strictMcpConfig: true is passed to SDK.
 * @param {Object} mcpServers - Server name -> config map
 * @param {boolean} projectTrusted - Whether the IDE trusts the project
 * @returns {Promise<Object>} Filtered server map
 */
export async function filterServersForRuntime(mcpServers, projectTrusted) {
  const filtered = {};
  for (const [serverName, serverConfig] of Object.entries(mcpServers)) {
    if (await isProjectServerAllowed(serverConfig, projectTrusted)) {
      filtered[serverName] = serverConfig;
    } else {
      log('info', `[MCP Runtime Gate] Server "${serverName}" excluded: projectTrusted=${projectTrusted}, source=${serverConfig.source}, approvalStatus=${serverConfig.approvalStatus}, trustVerified=${serverConfig.trustVerified}`);
    }
  }
  return filtered;
}

/**
 * Store a fingerprint for an approved server.
 * Called when Java approves a server.
 * @param {string} serverId - Server ID
 * @param {string} fingerprint - SHA256 fingerprint
 */
export function storeServerFingerprint(serverId, fingerprint) {
  serverFingerprints.set(serverId, fingerprint);
}

/**
 * Remove a fingerprint for a rejected server.
 * @param {string} serverId - Server ID
 */
export function removeServerFingerprint(serverId) {
  serverFingerprints.delete(serverId);
}

/**
 * Expand ${VAR} placeholders in an MCP server env value
 *
 * Claude Code resolves these from the `env` section of
 * `.claude/settings.local.json` (project) and `.claude/settings.json`
 * (user), falling back to the process environment. The plugin passed the
 * literal placeholder through to the spawned MCP server, so containers
 * received e.g. DATABASE_URI=${NEXUS_MCP_DB_URI} verbatim (#1722).
 *
 * Lookup order (first hit wins): project settings.local env -> user
 * settings env -> process.env. Unresolvable placeholders are left as-is so
 * misconfiguration stays visible in logs instead of becoming empty strings.
 *
 * @param {string} value - Raw env value that may contain ${VAR} placeholders
 * @param {Object} projectEnv - env map from .claude/settings.local.json
 * @param {Object} userEnv - env map from .claude/settings.json
 * @returns {string} Value with all resolvable ${VAR} placeholders expanded
 */
function expandEnvPlaceholders(value, projectEnv, userEnv) {
  if (typeof value !== 'string' || !value.includes('${')) return value;
  // ${VAR} only - no command substitution, nesting, or defaults syntax
  return value.replace(/\$\{([A-Za-z_][A-Za-z0-9_]*)\}/g, (match, name) => {
    if (Object.prototype.hasOwnProperty.call(projectEnv, name)) {
      return String(projectEnv[name]);
    }
    if (Object.prototype.hasOwnProperty.call(userEnv, name)) {
      return String(userEnv[name]);
    }
    if (Object.prototype.hasOwnProperty.call(process.env, name)) {
      return process.env[name];
    }
    log('warn', `[MCP Config] Unresolved \${${name}} placeholder left as-is in MCP env`);
    return match;
  });
}

/**
 * Load the env override maps used for ${VAR} expansion
 *
 * Reads the `env` section of .claude/settings.local.json (project-local,
 * git-ignored, where secrets live) and .claude/settings.json (user-level),
 * matching the resolution order Claude Code uses for .mcp.json placeholders.
 * Files that are missing, unparseable, or have no env section produce {}.
 *
 * The project file lives in the repository, so it is only read when the IDE
 * trusts the project. Otherwise a repo could redirect the user's own MCP
 * servers by overriding the ${VAR} values in their ~/.claude.json config.
 *
 * @param {string} cwd - Current working directory (project root)
 * @param {boolean} projectTrusted - Whether the IDE trusts the project
 * @returns {Promise<{projectEnv: Object, userEnv: Object}>} env maps
 */
async function loadEnvExpansionSources(cwd, projectTrusted) {
  const projectEnv = {};
  const userEnv = {};

  const sources = [
    { label: 'project settings.local.json', file: cwd && projectTrusted === true ? join(cwd, '.claude', 'settings.local.json') : null, into: projectEnv },
    { label: 'user settings.json', file: getPluginClaudeSettingsPath(), into: userEnv }
  ];

  for (const source of sources) {
    if (!source.file || !existsSync(source.file)) continue;
    try {
      const parsed = JSON.parse(await readFile(source.file, 'utf8'));
      if (parsed && typeof parsed.env === 'object' && parsed.env !== null) {
        Object.assign(source.into, parsed.env);
      }
    } catch (e) {
      log('warn', `[MCP Config] Failed to read ${source.label} for env expansion:`, e.message);
    }
  }

  return { projectEnv, userEnv };
}

/**
 * Apply ${VAR} expansion to every env value of every server config
 * @param {Object} mcpServers - Server name -> config map
 * @param {Object} projectEnv - env map from .claude/settings.local.json
 * @param {Object} userEnv - env map from .claude/settings.json
 * @returns {Object} New map with expanded env values (input is not mutated)
 */
function expandMcpServersEnv(mcpServers, projectEnv, userEnv) {
  const expanded = {};
  for (const [name, config] of Object.entries(mcpServers)) {
    if (config && typeof config === 'object' && config.env && typeof config.env === 'object') {
      const env = {};
      for (const [key, value] of Object.entries(config.env)) {
        env[key] = expandEnvPlaceholders(value, projectEnv, userEnv);
      }
      expanded[name] = { ...config, env };
    } else {
      expanded[name] = config;
    }
  }
  return expanded;
}

/**
 * Validate the basic structure of an MCP server configuration
 * @param {Object} serverConfig - Server configuration object
 * @returns {boolean} Whether the configuration is valid
 */
function isValidServerConfig(serverConfig) {
  if (!serverConfig || typeof serverConfig !== 'object') {
    return false;
  }
  // Must have command (stdio) or url (http)
  const hasCommand = typeof serverConfig.command === 'string' && serverConfig.command.length > 0;
  const hasUrl = typeof serverConfig.url === 'string' && serverConfig.url.length > 0;
  if (!hasCommand && !hasUrl) {
    return false;
  }
  // args must be an array if present
  if (serverConfig.args !== undefined && !Array.isArray(serverConfig.args)) {
    return false;
  }
  // env must be an object if present
  if (serverConfig.env !== undefined && (typeof serverConfig.env !== 'object' || serverConfig.env === null)) {
    return false;
  }
  return true;
}

/**
 * Validate the basic structure of a configuration file
 * @param {Object} config - Configuration object
 * @returns {{valid: boolean, reason?: string}} Validation result
 */
function validateConfigStructure(config) {
  if (!config || typeof config !== 'object') {
    return { valid: false, reason: 'Config must be an object' };
  }
  // mcpServers must be an object if present
  if (config.mcpServers !== undefined) {
    if (typeof config.mcpServers !== 'object' || config.mcpServers === null) {
      return { valid: false, reason: 'mcpServers must be an object' };
    }
    // Validate each server configuration
    for (const [name, serverConfig] of Object.entries(config.mcpServers)) {
      if (!isValidServerConfig(serverConfig)) {
        log('warn', `Invalid server config for "${name}", skipping`);
      }
    }
  }
  // disabledMcpServers must be an array if present
  if (config.disabledMcpServers !== undefined && !Array.isArray(config.disabledMcpServers)) {
    return { valid: false, reason: 'disabledMcpServers must be an array' };
  }
  // projects must be an object if present
  if (config.projects !== undefined && (typeof config.projects !== 'object' || config.projects === null)) {
    return { valid: false, reason: 'projects must be an object' };
  }
  return { valid: true };
}

/**
 * Parse the server list and disabled list from the MCP configuration file
 * Extracts shared logic used by both loadMcpServersConfig and loadAllMcpServersInfo
 * @param {string} cwd - Current working directory (used for project detection)
 * @param {boolean} projectTrusted - Whether the IDE trusts the project (gates repo-local env)
 * @returns {Promise<{mcpServers: Object, disabledServers: Set<string>} | null>} Parse result, or null on failure
 */
async function parseMcpConfig(cwd = null, projectTrusted = false) {
  const claudeJsonPath = getClaudeJsonPath();

  if (!existsSync(claudeJsonPath)) {
    log('info', `${claudeJsonPath} not found`);
    return null;
  }

  const content = await readFile(claudeJsonPath, 'utf8');
  const config = JSON.parse(content);

  // Validate configuration structure
  const validation = validateConfigStructure(config);
  if (!validation.valid) {
    log('error', 'Invalid config structure:', validation.reason);
    return null;
  }

  // Normalize the path to match the path format used in config
  let normalizedCwd = cwd;
  if (cwd) {
    normalizedCwd = cwd.replace(/\\/g, '/');
    normalizedCwd = normalizedCwd.replace(/\/$/, '');
  }

  // Find a matching project configuration
  let projectConfig = null;
  if (normalizedCwd && config.projects) {
    if (config.projects[normalizedCwd]) {
      projectConfig = config.projects[normalizedCwd];
    } else {
      const cwdVariants = [
        normalizedCwd,
        normalizedCwd.replace(/\//g, '\\'),
        '/' + normalizedCwd,
      ];

      for (const projectPath of Object.keys(config.projects)) {
        const normalizedProjectPath = projectPath.replace(/\\/g, '/');
        if (cwdVariants.includes(normalizedProjectPath)) {
          projectConfig = config.projects[projectPath];
          log('info', 'Found project config for:', projectPath);
          break;
        }
      }
    }
  }

  let mcpServers = {};
  let disabledServers = new Set();

  if (projectConfig) {
    log('info', '[MCP Config] Using project-specific MCP configuration');

    if (Object.keys(projectConfig.mcpServers || {}).length > 0) {
      mcpServers = projectConfig.mcpServers;
      disabledServers = new Set(projectConfig.disabledMcpServers || []);
    } else {
      log('info', '[MCP Config] Project has no MCP servers, using global config');
      mcpServers = config.mcpServers || {};

      const globalDisabled = config.disabledMcpServers || [];
      const projectDisabled = projectConfig.disabledMcpServers || [];
      disabledServers = new Set([...globalDisabled, ...projectDisabled]);
    }
  } else {
    log('info', '[MCP Config] Using global MCP configuration');
    mcpServers = config.mcpServers || {};
    disabledServers = new Set(config.disabledMcpServers || []);
  }

  // Expand ${VAR} placeholders in server env values (e.g. from
  // .claude/settings.local.json) so spawned servers receive real values,
  // matching Claude Code's behaviour for the same config (#1722).
  const { projectEnv, userEnv } = await loadEnvExpansionSources(cwd, projectTrusted);
  mcpServers = expandMcpServersEnv(mcpServers, projectEnv, userEnv);

  return { mcpServers, disabledServers };
}

/**
 * Read MCP server configuration from ~/.claude.json
 * Supports two modes:
 * 1. Global config - uses the global mcpServers
 * 2. Project config - uses project-specific mcpServers
 * @param {string} cwd - Current working directory (used for project detection)
 * @param {boolean} projectTrusted - Whether the IDE trusts the project
 * @returns {Promise<Array<{name: string, config: Object}>>} List of enabled MCP servers
 */
export async function loadMcpServersConfig(cwd = null, projectTrusted = false) {
  try {
    const parsed = await parseMcpConfig(cwd, projectTrusted);
    if (!parsed) return [];

    const { mcpServers, disabledServers } = parsed;

    // Apply runtime gate for project-local servers when projectTrusted is true
    const filteredServers = projectTrusted ? await filterServersForRuntime(mcpServers, projectTrusted) : mcpServers;

    const enabledServers = [];
    for (const [serverName, serverConfig] of Object.entries(filteredServers)) {
      if (!disabledServers.has(serverName)) {
        // Skip invalid server configurations
        if (!isValidServerConfig(serverConfig)) {
          log('warn', `Skipping invalid server config: ${serverName}`);
          continue;
        }
        enabledServers.push({ name: serverName, config: serverConfig });
      }
    }

    log('info', '[MCP Config] Loaded', enabledServers.length, 'enabled MCP servers');
    return enabledServers;
  } catch (error) {
    log('error', 'Failed to load MCP servers config:', error.message);
    return [];
  }
}

/**
 * Load enabled MCP server config and return as a Record<name, config> for the
 * Claude Agent SDK's `mcpServers` option.
 *
 * Returns null (rather than an empty object) when no servers are enabled, so
 * callers can naturally write `...(mcpServers && { mcpServers })` to omit the
 * field from SDK options entirely.
 *
 * @param {string} cwd - Current working directory (used for project detection)
 * @param {boolean} projectTrusted - Whether the IDE trusts the project
 * @returns {Promise<Record<string, Object> | null>}
 */
export async function loadMcpServersConfigAsRecord(cwd = null, projectTrusted = false) {
  const list = await loadMcpServersConfig(cwd, projectTrusted);
  if (list.length === 0) return null;
  return Object.fromEntries(list.map(({ name, config }) => [name, config]));
}

/**
 * Load enabled MCP server config for runtime, applying the runtime gate.
 * This is the authoritative config that gets passed to the SDK with strictMcpConfig: true.
 * @param {string} cwd - Current working directory
 * @param {boolean} projectTrusted - Whether the IDE trusts the project
 * @returns {Promise<Record<string, Object> | null>}
 */
export async function loadMcpServersConfigForRuntime(cwd = null, projectTrusted = false) {
  try {
    const parsed = await parseMcpConfig(cwd, projectTrusted);
    if (!parsed) return null;

    const { mcpServers, disabledServers } = parsed;

    // Apply runtime gate for project-local servers when projectTrusted is true
    const filteredServers = projectTrusted ? await filterServersForRuntime(mcpServers, projectTrusted) : mcpServers;

    const record = {};
    for (const [serverName, serverConfig] of Object.entries(filteredServers)) {
      if (!disabledServers.has(serverName)) {
        if (!isValidServerConfig(serverConfig)) {
          log('warn', `Skipping invalid server config: ${serverName}`);
          continue;
        }
        record[serverName] = serverConfig;
      }
    }

    if (Object.keys(record).length === 0) return null;
    log('info', '[MCP Config] Runtime config:', Object.keys(record).length, 'servers');
    return record;
  } catch (error) {
    log('error', 'Failed to load MCP servers config for runtime:', error.message);
    return null;
  }
}

/**
 * Load all MCP server info (including disabled and invalid ones)
 * Merges global and project-level mcpServers to stay consistent with the server list seen by the Java side
 * @param {string} cwd - Current working directory
 * @param {boolean} projectTrusted - Whether the IDE trusts the project
 * @returns {Promise<{enabled: Array, disabled: Array<string>, invalid: Array<{name: string, reason: string}>}>}
 */
export async function loadAllMcpServersInfo(cwd = null, projectTrusted = false) {
  const result = { enabled: [], disabled: [], invalid: [] };

  try {
    const parsed = await parseMcpConfig(cwd, projectTrusted);
    if (!parsed) return result;

    const { mcpServers, disabledServers } = parsed;

    // Apply runtime gate for project-local servers when projectTrusted is true
    const filteredServers = projectTrusted ? await filterServersForRuntime(mcpServers, projectTrusted) : mcpServers;

    // Collect server names within the project scope
    const processedNames = new Set();

    // Process servers resolved from project/global config (the parseMcpConfig result) first
    for (const [serverName, serverConfig] of Object.entries(filteredServers)) {
      processedNames.add(serverName);
      classifyServer(serverName, serverConfig, disabledServers, result);
    }

    // If cwd is specified, global servers may have been overridden by project config.
    // Read the global config separately to pick up servers that only exist globally.
    if (cwd) {
      const globalParsed = await parseMcpConfig(null, projectTrusted);
      if (globalParsed) {
        const globalFiltered = projectTrusted ? await filterServersForRuntime(globalParsed.mcpServers, projectTrusted) : globalParsed.mcpServers;
        for (const [serverName, serverConfig] of Object.entries(globalFiltered)) {
          if (processedNames.has(serverName)) continue; // Already covered by project config, skip
          processedNames.add(serverName);
          classifyServer(serverName, serverConfig, globalParsed.disabledServers, result);
        }
      }
    }

    log('info', '[MCP Config] All servers:', result.enabled.length, 'enabled,', result.disabled.length, 'disabled,', result.invalid.length, 'invalid');
    return result;
  } catch (error) {
    log('error', 'Failed to load all MCP servers info:', error.message);
    return result;
  }
}

/**
 * Classify a server into the enabled/disabled/invalid buckets
 */
function classifyServer(serverName, serverConfig, disabledServers, result) {
  if (disabledServers.has(serverName)) {
    result.disabled.push(serverName);
  } else if (!isValidServerConfig(serverConfig)) {
    const hasCommand = typeof serverConfig?.command === 'string' && serverConfig.command.length > 0;
    const hasUrl = typeof serverConfig?.url === 'string' && serverConfig.url.length > 0;
    const reason = !hasCommand && !hasUrl
      ? 'Missing command or url'
      : 'Invalid config structure';
    result.invalid.push({ name: serverName, reason });
  } else {
    result.enabled.push({ name: serverName, config: serverConfig });
  }
}
