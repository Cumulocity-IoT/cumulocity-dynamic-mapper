import '../../shared';
import { getTypeOf, isExpression, sortObjectKeys } from './value.util';

describe('value.util', () => {
  describe('isExpression', () => {
    it('is false for plain paths', () => {
      expect(isExpression('c8yTemperature.T.value')).toBeFalse();
      expect(isExpression('a_b[0]')).toBeFalse();
    });

    it('is true for each special expression character', () => {
      for (const ch of ['$', '(', ')', '&', ' ', '+', '-', '/', '*', '=']) {
        expect(isExpression(`a${ch}b`)).withContext(`char "${ch}"`).toBeTrue();
      }
    });
  });

  describe('getTypeOf', () => {
    it('classifies values', () => {
      expect(getTypeOf(null)).toBe('null');
      expect(getTypeOf(undefined)).toBe('undefined');
      expect(getTypeOf('s')).toBe('String');
      expect(getTypeOf([])).toBe('Array');
      expect(getTypeOf({})).toBe('Object');
      expect(getTypeOf(false)).toBe('Boolean');
      expect(getTypeOf(0)).toBe('Number');
      expect(getTypeOf(() => 1)).toBe("don't know");
    });
  });

  describe('sortObjectKeys', () => {
    it('sorts keys alphabetically with underscore keys last', () => {
      const out = sortObjectKeys({ _z: 1, b: 2, _a: 3, a: 4 });
      expect(Object.keys(out)).toEqual(['a', 'b', '_a', '_z']);
    });

    it('can keep underscore keys in the sorted order', () => {
      const out = sortObjectKeys({ b: 1, _a: 2, a: 3 }, { underscoreKeysAtEnd: false });
      expect(Object.keys(out)).toEqual(['_a', 'a', 'b']);
    });

    it('uses a custom sort function', () => {
      const out = sortObjectKeys({ a: 1, b: 2, c: 3 }, { sortFn: (x: string, y: string) => y.localeCompare(x) });
      expect(Object.keys(out)).toEqual(['c', 'b', 'a']);
    });

    it('is shallow: nested objects keep their key order and identity', () => {
      const nested = { z: 1, a: 2 };
      const out = sortObjectKeys({ b: nested, a: 1 });
      expect(out['b']).toBe(nested);
      expect(Object.keys(out['b'])).toEqual(['z', 'a']);
    });

    it('keeps arrays as values and does not mutate the input', () => {
      const input = { b: [3, 1], a: 1 };
      const out = sortObjectKeys(input);
      expect(out['b']).toEqual([3, 1]);
      expect(Object.keys(input)).toEqual(['b', 'a']);
    });

    it('returns an empty object for an empty input', () => {
      expect(sortObjectKeys({})).toEqual({});
    });
  });
});
