/** Result of comparing the UI package version with the microservice version. */
export type VersionCompatibility = 'compatible' | 'patch-mismatch' | 'ui-outdated' | 'backend-outdated' | 'unknown';

function parseVersion(version: string | undefined): [number, number, number] | undefined {
  const match = /^v?(\d+)\.(\d+)(?:\.(\d+))?/.exec((version ?? '').trim());
  return match ? [Number(match[1]), Number(match[2]), Number(match[3] ?? 0)] : undefined;
}

/**
 * UI and microservice are released together and talk over an internal REST API. A different
 * major or minor is incompatible; a different patch only deserves a gentle hint.
 * A missing backend version comes from a microservice that predates the version check. That cannot tell a patch
 * difference from an incompatible release line, so it is 'unknown' and never raises the incompatibility warning.
 */
export function checkVersionCompatibility(
  uiVersion: string,
  backendVersion: string | undefined
): VersionCompatibility {
  const ui = parseVersion(uiVersion);
  if (!ui) return 'unknown';
  const backend = parseVersion(backendVersion);
  if (!backend) return 'unknown';
  if (ui[0] === backend[0] && ui[1] === backend[1]) {
    return ui[2] === backend[2] ? 'compatible' : 'patch-mismatch';
  }
  const uiIsOlder = ui[0] < backend[0] || (ui[0] === backend[0] && ui[1] < backend[1]);
  return uiIsOlder ? 'ui-outdated' : 'backend-outdated';
}
