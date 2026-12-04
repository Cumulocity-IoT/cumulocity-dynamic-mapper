import { checkVersionCompatibility } from './version-compatibility';

describe('checkVersionCompatibility', () => {
  it('detects an outdated UI', () => {
    expect(checkVersionCompatibility('6.1.2', '6.6.2')).toBe('ui-outdated');
    expect(checkVersionCompatibility('5.9.0', '6.0.0')).toBe('ui-outdated');
  });

  it('detects an outdated microservice', () => {
    expect(checkVersionCompatibility('6.6.2', '6.1.2')).toBe('backend-outdated');
    expect(checkVersionCompatibility('6.6.2', undefined)).toBe('backend-outdated');
  });

  it('flags a patch difference as a mild mismatch', () => {
    expect(checkVersionCompatibility('6.6.4', '6.6.2')).toBe('patch-mismatch');
    expect(checkVersionCompatibility('6.6.2', '6.6.4')).toBe('patch-mismatch');
  });

  it('treats identical versions as compatible, ignoring suffixes', () => {
    expect(checkVersionCompatibility('6.6.2', '6.6.2')).toBe('compatible');
    expect(checkVersionCompatibility('6.6.2', '6.6.2-SNAPSHOT')).toBe('compatible');
  });

  it('returns unknown for an unparsable UI version', () => {
    expect(checkVersionCompatibility('dev', '6.6.2')).toBe('unknown');
  });
});
