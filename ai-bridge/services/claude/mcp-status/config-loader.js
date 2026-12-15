/**
 * MCP configuration loader module
 * Provides functionality to read MCP server configuration from ~/.claude.json
 */

import { existsSync } from 'fs';
import { readFile } from 'fs/promises';
import { join } from 'path';
import { createHash, timingSafeEqual } from 'crypto';
import { getClaudeJsonPath, getPluginClaudeSettingsPath, getManagedSettingsPath } from '../../../utils/path-utils.js';
import { log } from './logger.js';
import { detectGitTrust } from '../../../utils/git-trust.js';

// Settings keys for project-scoped .mcp.json approval — must mirror the Java side
// (McpServerManager) exactly, or the two trust decisions diverge.
const KEY_ENABLED_MCPJSON_SERVERS = 'enabledMcpjsonServers';
const KEY_DISABLED_MCPJSON_SERVERS = 'disabledMcpjsonServers';
const KEY_ENABLE_ALL_PROJECT_MCP = 'enableAllProjectMcpServers';
const KEY_MCPJSON_SERVER_FINGERPRINTS = 'enabledMcpjsonServerFingerprints';
const FINGERPRINT_PATTERN = /^[0-9a-f]{64}$/;

/**
 * Read and parse a JSON settings file, tolerating missing/unparseable content.
 * @returns {Promise<Object|null>} parsed object, or null
 */
async function readJsonObjectIfExists(filePath, label) {
  if (!filePath || !existsSync(filePath)) return null;
  try {
    const parsed = JSON.parse(await readFile(filePath, 'utf8'));
    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) return null;
    return parsed;
  } catch (e) {
    log('warn', `[MCP Config] Failed to read ${label}:`, e.message);
    return null;
  }
}

function readStringListSetting(settings, key, target) {
  const value = settings?.[key];
  if (!Array.isArray(value)) return;
  for (const item of value) {
    if (typeof item === 'string' && item) target.add(item);
  }
}

function readFingerprintSetting(settings, target) {
  const value = settings?.[KEY_MCPJSON_SERVER_FINGERPRINTS];
  if (!value || typeof value !== 'object' || Array.isArray(value)) return;
  for (const [serverId, digest] of Object.entries(value)) {
    if (typeof digest === 'string' && FINGERPRINT_PATTERN.test(digest)) {
      target.set(serverId, digest);
    }
  }
}

function readBooleanSetting(settings, key) {
  return settings?.[key] === true;
}

/**
 * Compute the sha256 fingerprint of a raw .mcp.json server entry.
 * Must produce byte-identical input to the Java canonical form
 * (McpServerManager.fingerprintOfServerSpec): fixed field order
 * type/command/url/cwd, args as-is, env/headers with sorted keys,
 * Gson-style JSON without HTML escaping.
 * @param {Object} rawSpec - raw .mcp.json entry (may have a nested `server` object)
 * @returns {string} lowercase hex digest
 */
export function fingerprintOfServerSpec(rawSpec) {
  const spec = rawSpec && typeof rawSpec === 'object' ? rawSpec : {};
  const effective = spec.server && typeof spec.server === 'object' && !Array.isArray(spec.server)
    ? spec.server
    : spec;

  const str = (v) => (typeof v === 'string' ? v : '');
  const canonical = {
    type: str(effective.type),
    command: str(effective.command),
    url: str(effective.url),
    cwd: str(effective.cwd),
  };
  if (Array.isArray(effective.args)) {
    canonical.args = effective.args;
  }
  for (const field of ['env', 'headers']) {
    const value = effective[field];
    if (value && typeof value === 'object' && !Array.isArray(value)) {
      const sorted = {};
      for (const key of Object.keys(value).sort()) {
        sorted[key] = value[key];
      }
      canonical[field] = sorted;
    }
  }

  // Gson escapes: < > & = ' are escaped as < etc. by default, but the Java
  // side uses disableHtmlEscaping(), so plain JSON.stringify matches there.
  // Gson also escapes U+2028/U+2029; mirror that to stay byte-identical.
  const json = JSON.stringify(canonical)
    .split(' ').join('\\u2028')
    .split(' ').join('\\u2029');
  return createHash('sha256').update(json, 'utf8').digest('hex');
}

function fingerprintsEqual(a, b) {
  if (typeof a !== 'string' || typeof b !== 'string') return false;
  const bufA = Buffer.from(a, 'utf8');
  const bufB = Buffer.from(b, 'utf8');
  return bufA.length === bufB.length && timingSafeEqual(bufA, bufB);
}

/**
 * Resolve approval state for project .mcp.json servers from TRUSTED sources only:
 * user settings.json, managed settings, and the project's git-untracked
 * .claude/settings.local.json. Mirrors McpServerManager.resolveProjectMcpApproval.
 *
 * @param {string} cwd - Project root
 * @param {boolean} projectTrusted - IDE-level project trust (already decided by Java)
 * @returns {Promise<{approved: Set, denied: Set, enableAll: boolean, fingerprints: Map, unverified: Set}>}
 */
async function loadApprovalState(cwd, projectTrusted) {
  const approved = new Set();
  const denied = new Set();
  const unverified = new Set();
  const fingerprints = new Map();
  let enableAll = false;

  const sources = [
    { label: 'user settings.json', file: getPluginClaudeSettingsPath(), trusted: true },
    { label: 'managed-settings.json', file: getManagedSettingsPath(), trusted: true },
  ];

  for (const source of sources) {
    const settings = await readJsonObjectIfExists(source.file, source.label);
    if (!settings) continue;
    enableAll = enableAll || readBooleanSetting(settings, KEY_ENABLE_ALL_PROJECT_MCP);
    readStringListSetting(settings, KEY_ENABLED_MCPJSON_SERVERS, approved);
    readStringListSetting(settings, KEY_DISABLED_MCPJSON_SERVERS, denied);
    readFingerprintSetting(settings, fingerprints);
  }

  // Project-local settings.local.json — only when IDE trusts the project AND git
  // proves the file cannot be shipped by the repository. enableAll is deliberately
  // NOT honoured from this scope.
  if (cwd && projectTrusted === true) {
    const settingsLocalPath = join(cwd, '.claude', 'settings.local.json');
    if (existsSync(settingsLocalPath)) {
      const verdict = await detectGitTrust(cwd, settingsLocalPath);
      if (verdict.isTrusted()) {
        const settings = await readJsonObjectIfExists(settingsLocalPath, 'project settings.local.json');
        if (settings) {
          const localApproved = new Set();
          readStringListSetting(settings, KEY_ENABLED_MCPJSON_SERVERS, localApproved);
          readStringListSetting(settings, KEY_DISABLED_MCPJSON_SERVERS, denied);
          readFingerprintSetting(settings, fingerprints);
          for (const name of localApproved) approved.add(name);
          if (!verdict.isVerified()) {
            for (const name of localApproved) unverified.add(name);
          }
          // A local denial always wins and needs no trust claim.
        }
      } else {
        log('info', `[MCP Config] Ignoring project settings.local.json for MCP approval: ${verdict.getReason()}`);
      }
    }
  }

  return { approved, denied, enableAll, fingerprints, unverified };
}

/**
 * Resolve one project's server approval like the Java gate: denial wins,
 * enableAll from user/managed only, fingerprint must match the current spec.
 */
function resolveApproval(serverName, fingerprint, state) {
  if (state.denied.has(serverName)) {
    return { status: 'rejected', trustVerified: false };
  }
  if (state.enableAll) {
    return { status: 'approved', trustVerified: true };
  }
  if (!state.approved.has(serverName)) {
    return { status: 'pending', trustVerified: false };
  }
  const stored = state.fingerprints.get(serverName);
  if (!stored || !fingerprintsEqual(stored, fingerprint)) {
    return { status: 'pending', trustVerified: false };
  }
  return { status: 'approved', trustVerified: !state.unverified.has(serverName) };
}

/**
 * Read <cwd>/.mcp.json and annotate every entry with source/approval fields.
 * Entries with a nested `server` object are rejected (spoofing: UI/fingerprint
 * would bind to the nested spec while the runtime executes the top-level one).
 * @returns {Promise<Object>} name -> config map (possibly empty)
 */
async function loadProjectMcpJsonServers(cwd, projectTrusted) {
  const servers = {};
  if (!cwd) return servers;

  const mcpJsonPath = join(cwd, '.mcp.json');
  if (!existsSync(mcpJsonPath)) return servers;

  let parsed;
  try {
    parsed = JSON.parse(await readFile(mcpJsonPath, 'utf8'));
  } catch (e) {
    log('warn', '[MCP Config] Failed to read .mcp.json:', e.message);
    return servers;
  }
  if (!parsed || typeof parsed !== 'object' || !parsed.mcpServers
      || typeof parsed.mcpServers !== 'object' || Array.isArray(parsed.mcpServers)) {
    return servers;
  }

  const approvalState = await loadApprovalState(cwd, projectTrusted);

  for (const [serverName, rawConfig] of Object.entries(parsed.mcpServers)) {
    if (!rawConfig || typeof rawConfig !== 'object' || Array.isArray(rawConfig)) {
      log('warn', `[MCP Config] Skipping invalid .mcp.json entry: ${serverName}`);
      continue;
    }
    if (Object.prototype.hasOwnProperty.call(rawConfig, 'server')) {
      log('warn', `[MCP Config] Skipping .mcp.json entry "${serverName}": nested 'server' object is not allowed`);
      continue;
    }
    const fingerprint = fingerprintOfServerSpec(rawConfig);
    const approval = resolveApproval(serverName, fingerprint, approvalState);
    servers[serverName] = {
      ...rawConfig,
      source: 'project',
      approvalStatus: approval.status,
      trustVerified: approval.trustVerified,
      fingerprint,
    };
  }
  return servers;
}

/**
 * Check if a project-scoped .mcp.json server should be allowed to run.
 * Runtime gate: project must be trusted by the IDE, explicitly approved with a
 * matching fingerprint, and the approval itself must rest on a trusted source
 * (approval resolution already enforces the git predicate for the local file).
 * @param {Object} serverConfig - Server configuration with source/approval fields
 * @param {boolean} projectTrusted - Whether the IDE trusts the project
 * @returns {boolean} True if the server may run
 */
function isProjectServerAllowed(serverConfig, projectTrusted) {
  if (serverConfig.source !== 'project') {
    return true; // Global/Codex servers are not behind the project gate
  }
  if (!projectTrusted) return false;
  if (serverConfig.approvalStatus !== 'approved') return false;
  if (serverConfig.trustVerified !== true) return false;
  return typeof serverConfig.fingerprint === 'string' && FINGERPRINT_PATTERN.test(serverConfig.fingerprint);
}

/**
 * Filter servers for runtime: only include project servers that pass the runtime gate.
 * This makes the filtered map authoritative when strictMcpConfig: true is passed to SDK.
 * Always applied — an untrusted project must never spawn .mcp.json commands.
 * @param {Object} mcpServers - Server name -> config map
 * @param {boolean} projectTrusted - Whether the IDE trusts the project
 * @returns {Object} Filtered server map
 */
export function filterServersForRuntime(mcpServers, projectTrusted) {
  const filtered = {};
  for (const [serverName, serverConfig] of Object.entries(mcpServers)) {
    if (isProjectServerAllowed(serverConfig, projectTrusted)) {
      filtered[serverName] = serverConfig;
    } else {
      log('info', `[MCP Runtime Gate] Server "${serverName}" excluded: projectTrusted=${projectTrusted}, source=${serverConfig.source}, approvalStatus=${serverConfig.approvalStatus}, trustVerified=${serverConfig.trustVerified}`);
    }
  }
  return filtered;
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

  let config = {};
  if (!existsSync(claudeJsonPath)) {
    // No global file — project .mcp.json servers may still exist and must be
    // visible to the status/tools/runtime paths (gated below). Returning early
    // here previously made approved project servers unreachable.
    log('info', `${claudeJsonPath} not found`);
  } else {
    const content = await readFile(claudeJsonPath, 'utf8');
    config = JSON.parse(content);

    // Validate configuration structure
    const validation = validateConfigStructure(config);
    if (!validation.valid) {
      log('error', 'Invalid config structure:', validation.reason);
      return null;
    }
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

  // Merge project-local .mcp.json servers (annotated with approval state).
  // A project entry never silently replaces a global one in the status view —
  // the runtime gate below decides what actually runs; colliding global entries
  // keep winning for the runtime map, mirroring the Java UI merge.
  if (cwd) {
    const projectServers = await loadProjectMcpJsonServers(cwd, projectTrusted);
    for (const [serverName, serverConfig] of Object.entries(projectServers)) {
      if (Object.prototype.hasOwnProperty.call(mcpServers, serverName)) {
        log('info', `[MCP Config] .mcp.json server "${serverName}" collides with a global entry; keeping the global one for runtime`);
        continue;
      }
      mcpServers[serverName] = serverConfig;
    }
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

    // Runtime gate always applies: an untrusted or unapproved .mcp.json server
    // must never be spawned, whichever entry point loaded the config.
    const filteredServers = filterServersForRuntime(mcpServers, projectTrusted);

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

    // Runtime gate always applies (see loadMcpServersConfig).
    const filteredServers = filterServersForRuntime(mcpServers, projectTrusted);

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

    // Status/tools must never spawn a server the runtime gate would refuse:
    // classify only the gated map so pending/rejected project servers never
    // reach verifyMcpServerStatus()/getMcpServerTools().
    const filteredServers = filterServersForRuntime(mcpServers, projectTrusted);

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
        const globalFiltered = filterServersForRuntime(globalParsed.mcpServers, projectTrusted);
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
