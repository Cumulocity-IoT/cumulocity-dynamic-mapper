import { Direction, Mapping, RepairStrategy, Substitution } from '../../shared';
import {
  coerceRepairStrategy,
  duplicateTargetIssues,
  identityTokenIssue,
  TranslateFn,
  validateSmartFunctionCode
} from './ai-result-validation';

// Renders the key with its params so assertions can see what was passed.
const t: TranslateFn = (key, params) =>
  Object.entries(params ?? {}).reduce((s, [k, v]) => s.replace(`{{${k}}}`, String(v)), key);

const sub = (pathSource: string, pathTarget: string): Substitution => ({ pathSource, pathTarget }) as Substitution;
const mapping = (o: Partial<Mapping>): Mapping => ({ useExternalId: false, externalIdType: '', ...o }) as Mapping;

describe('ai-result-validation', () => {
  describe('duplicateTargetIssues', () => {
    it('reports nothing for unique targets and for an empty list', () => {
      expect(duplicateTargetIssues([], t)).toEqual([]);
      expect(duplicateTargetIssues([sub('a', 'x'), sub('b', 'y')], t)).toEqual([]);
    });

    it('reports each duplicated target once, however often it repeats', () => {
      const issues = duplicateTargetIssues([sub('a', 'x'), sub('b', 'x'), sub('c', 'x'), sub('d', 'y'), sub('e', 'y')], t);
      expect(issues.length).toBe(2);
      expect(issues[0]).toContain('"x"');
      expect(issues[1]).toContain('"y"');
    });
  });

  describe('identityTokenIssue', () => {
    it('accepts the c8ySourceId token when useExternalId is off (inbound target)', () => {
      expect(
        identityTokenIssue([sub('id', '_IDENTITY_.c8ySourceId')], mapping({ direction: Direction.INBOUND }), t)
      ).toBeNull();
    });

    it('flags externalId used while useExternalId is off', () => {
      const msg = identityTokenIssue([sub('id', '_IDENTITY_.externalId')], mapping({ direction: Direction.INBOUND }), t);
      expect(msg).toContain('"_IDENTITY_.externalId"');
      expect(msg).toContain('useExternalId=false');
      expect(msg).toContain('"_IDENTITY_.c8ySourceId"');
    });

    it('flags c8ySourceId used while an external id is configured', () => {
      const m = mapping({ direction: Direction.INBOUND, useExternalId: true, externalIdType: 'c8y_Serial' });
      const msg = identityTokenIssue([sub('id', '_IDENTITY_.c8ySourceId')], m, t);
      expect(msg).toContain('useExternalId=true');
    });

    it('checks the source path for outbound mappings and the target path for inbound', () => {
      const wrong = sub('_IDENTITY_.externalId', 'plain');
      expect(identityTokenIssue([wrong], mapping({ direction: Direction.OUTBOUND }), t)).not.toBeNull();
      expect(identityTokenIssue([wrong], mapping({ direction: Direction.INBOUND }), t)).toBeNull();
    });

    it('treats a missing direction as inbound', () => {
      expect(identityTokenIssue([sub('x', '_IDENTITY_.externalId')], mapping({}), t)).not.toBeNull();
    });

    it('does not flag a path that contains both tokens', () => {
      const path = '_IDENTITY_.externalId & _IDENTITY_.c8ySourceId';
      expect(identityTokenIssue([sub('x', path)], mapping({ direction: Direction.INBOUND }), t)).toBeNull();
    });
  });

  describe('validateSmartFunctionCode', () => {
    it('accepts valid code', () => {
      expect(validateSmartFunctionCode('function onMessage(m) { return []; }', t)).toEqual([]);
    });

    it('reports truncated code as one issue carrying the parser message', () => {
      const issues = validateSmartFunctionCode('function onMessage(m) { return [', t);
      expect(issues.length).toBe(1);
      expect(issues[0]).toContain('not valid JavaScript');
      expect(issues[0]).not.toContain('{{message}}');
    });

    it('strips ESM export/import statements before parsing', () => {
      const code = [
        "import { x } from 'y';",
        'export function onMessage(m) { return []; }',
        'export const k = 1;',
        'export { onMessage };'
      ].join('\n');
      expect(validateSmartFunctionCode(code, t)).toEqual([]);
    });

    it('does not strip export from the middle of a line', () => {
      expect(validateSmartFunctionCode('const a = 1; export function f() {}', t).length).toBe(1);
    });
  });

  describe('coerceRepairStrategy', () => {
    it('passes real strategy names through', () => {
      expect(coerceRepairStrategy('USE_FIRST_VALUE_OF_ARRAY')).toBe(RepairStrategy.USE_FIRST_VALUE_OF_ARRAY);
    });

    it('falls back to DEFAULT for unknown, differently cased, or non-string values', () => {
      for (const v of ['nope', 'default', '', null, undefined, 5, {}]) {
        expect(coerceRepairStrategy(v)).withContext(String(v)).toBe(RepairStrategy.DEFAULT);
      }
    });
  });
});
