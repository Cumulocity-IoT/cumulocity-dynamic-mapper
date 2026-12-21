import '../../shared';
import { validateProtectedFields } from './validation.util';

describe('validateProtectedFields', () => {
  const original = () => ({
    a: 1,
    _IDENTITY_: { c8ySourceId: '1' },
    _CONTEXT_DATA_: { api: 'EVENT' },
    _TOPIC_LEVEL_: ['x', 'y']
  });

  it('accepts an unchanged object', () => {
    expect(validateProtectedFields(original(), original())).toBeTrue();
  });

  it('accepts changes to unprotected fields', () => {
    expect(validateProtectedFields(original(), { ...original(), a: 2, extra: true })).toBeTrue();
  });

  it('rejects a changed protected token', () => {
    const updated = { ...original(), _IDENTITY_: { c8ySourceId: '2' } };
    expect(validateProtectedFields(original(), updated)).toBeFalse();
  });

  it('rejects a removed protected token', () => {
    const { _TOPIC_LEVEL_, ...updated } = original();
    expect(validateProtectedFields(original(), updated)).toBeFalse();
  });

  it('accepts adding a protected token that was absent originally', () => {
    expect(validateProtectedFields({ a: 1 }, original())).toBeTrue();
  });

  it('finds protected tokens nested at any depth', () => {
    const o = { wrap: { deep: { _CONTEXT_DATA_: { api: 'EVENT' } } } };
    const changed = { wrap: { deep: { _CONTEXT_DATA_: { api: 'ALARM' } } } };
    expect(validateProtectedFields(o, changed)).toBeFalse();
    expect(validateProtectedFields(o, { wrap: { deep: { _CONTEXT_DATA_: { api: 'EVENT' } } } })).toBeTrue();
  });

  it('compares array tokens by value', () => {
    const changed = { ...original(), _TOPIC_LEVEL_: ['x', 'z'] };
    expect(validateProtectedFields(original(), changed)).toBeFalse();
  });

  it('accepts non-object inputs', () => {
    expect(validateProtectedFields(null, undefined)).toBeTrue();
    expect(validateProtectedFields('x', 5)).toBeTrue();
  });
});
