import { pathToJsonata } from './util';

describe('pathToJsonata', () => {
  it('keeps plain names and nests with dots', () => {
    expect(pathToJsonata('a.b.c')).toBe('a.b.c');
  });

  it('writes array indexes as [n]', () => {
    expect(pathToJsonata('items[3].name')).toBe('items[3].name');
  });

  it('needs $ for an index at the root', () => {
    expect(pathToJsonata('[0].name')).toBe('$[0].name');
  });

  it('puts keys that are not plain names in backticks (my-field would be a subtraction)', () => {
    expect(pathToJsonata('my-field')).toBe('`my-field`');
    expect(pathToJsonata('a."high.value"')).toBe('a.`high.value`');
    expect(pathToJsonata('my field.x')).toBe('`my field`.x');
  });

  it('keeps a leading $ (the root)', () => {
    expect(pathToJsonata('$.deep.path')).toBe('$.deep.path');
  });

  it('leaves an empty path alone', () => {
    expect(pathToJsonata('')).toBe('');
  });
});
