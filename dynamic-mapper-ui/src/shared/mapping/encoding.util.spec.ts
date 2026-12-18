import { Direction, Mapping } from '../../shared';
import {
  base64ToBytes,
  base64ToString,
  bytesToBase64,
  serializeMappingsForExport,
  stringToBase64
} from './encoding.util';

describe('encoding.util', () => {
  it('round-trips ASCII and unicode strings', () => {
    for (const s of ['hello', 'Grüße, 世界 😀', '']) {
      expect(base64ToString(stringToBase64(s))).toBe(s);
    }
  });

  it('encodes ASCII to the standard base64 alphabet', () => {
    expect(stringToBase64('hello')).toBe('aGVsbG8=');
  });

  it('encodes unicode as UTF-8 bytes, not code units', () => {
    expect(stringToBase64('é')).toBe('w6k=');
    expect(base64ToString('w6k=')).toBe('é');
  });

  it('returns an empty string and warns for invalid base64', () => {
    const warn = spyOn(console, 'warn');
    expect(base64ToString('%%%not-base64%%%')).toBe('');
    expect(warn).toHaveBeenCalledTimes(1);
  });

  it('round-trips binary bytes including 0x00 and 0xFF', () => {
    const bytes = Uint8Array.from([0, 1, 127, 128, 254, 255]);
    expect(Array.from(base64ToBytes(bytesToBase64(bytes)))).toEqual(Array.from(bytes));
  });

  it('decodes empty input to zero bytes', () => {
    expect(base64ToBytes('').length).toBe(0);
  });

  it('base64ToBytes throws on invalid input (unlike base64ToString)', () => {
    expect(() => base64ToBytes('***')).toThrow();
  });

  describe('serializeMappingsForExport', () => {
    it('omits id and identifier but keeps other fields, pretty-printed', () => {
      const m = { id: '1', identifier: 'abc', name: 'M', direction: Direction.INBOUND } as Mapping;
      const out = serializeMappingsForExport([m]);
      expect(JSON.parse(out)).toEqual([{ name: 'M', direction: Direction.INBOUND }]);
      expect(out).toContain('\n  ');
    });

    it('serializes an empty list as an empty array', () => {
      expect(serializeMappingsForExport([])).toBe('[]');
    });

    it('does not mutate the input mappings', () => {
      const m = { id: '1', identifier: 'abc', name: 'M' } as Mapping;
      serializeMappingsForExport([m]);
      expect(m.id).toBe('1');
    });
  });
});
