import { resolve } from 'node:path';

// The isolated core receives only this run's workbench configuration and token.
// Spring CLI arguments in the driver additionally pin the bundled properties resource.
export function retrievalChildEnvironment(parent, dataDirectory, port, token, gitIsolation) {
  const env = { ...parent };
  const prefixes = ['WORKBENCH_', 'SPRING_', 'SERVER_', 'LOGGING_', 'MANAGEMENT_', 'GIT_'];
  const injections = new Set(['JAVA_TOOL_OPTIONS', '_JAVA_OPTIONS', 'JDK_JAVA_OPTIONS', 'JDK_JAVAC_OPTIONS', 'CLASSPATH', 'MAVEN_OPTS', 'MAVEN_ARGS', 'NODE_OPTIONS']);
  for (const name of Object.keys(env)) {
    const upper = name.toUpperCase();
    if (prefixes.some(prefix => upper.startsWith(prefix)) || /(?:TOKEN|SECRET|PASSWORD|API_?KEY|AUTHORIZATION|CREDENTIAL)/.test(upper) || injections.has(upper)) delete env[name];
  }
  if (gitIsolation) {
    const { configPath, hooksPath } = gitIsolation;
    if (typeof configPath !== 'string' || !configPath || typeof hooksPath !== 'string' || !hooksPath) throw new Error('Explicit run-owned Git isolation paths are required');
    Object.assign(env, { GIT_CONFIG_GLOBAL: configPath, GIT_CONFIG_SYSTEM: configPath, GIT_CONFIG_NOSYSTEM: '1', GIT_ATTR_NOSYSTEM: '1',
      GIT_CONFIG_COUNT: '3', GIT_CONFIG_KEY_0: 'core.attributesFile', GIT_CONFIG_VALUE_0: configPath,
      GIT_CONFIG_KEY_1: 'core.hooksPath', GIT_CONFIG_VALUE_1: hooksPath,
      GIT_CONFIG_KEY_2: 'core.excludesFile', GIT_CONFIG_VALUE_2: configPath });
  }
  return { ...env, WORKBENCH_PORT: String(port), WORKBENCH_TOKEN: token, WORKBENCH_DATA_DIR: dataDirectory,
    WORKBENCH_SHARED_CAPACITY_DIR: resolve(dataDirectory, 'shared-model-capacity') };
}
