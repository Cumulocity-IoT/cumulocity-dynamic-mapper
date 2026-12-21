import { SuggestInputTypeComponent } from './suggest-input.type.component';

describe('SuggestInputTypeComponent', () => {
  const make = (suggestions: unknown) => {
    const c: any = Object.create(SuggestInputTypeComponent.prototype);
    c.suggested = (SuggestInputTypeComponent.prototype as any).suggested;
    Object.defineProperty(c, 'props', { value: { suggestions } });
    const values: string[][] = [];
    c.suggested = { set: (v: string[]) => values.push(v) };
    return { c, values };
  };

  it('reads the suggestions when asked', () => {
    const { c, values } = make(() => ['time', 'severity']);
    c.refresh();
    expect(values).toEqual([['time', 'severity']]);
  });

  it('offers nothing without a provider or when it throws', () => {
    const a = make(undefined);
    a.c.refresh();
    expect(a.values).toEqual([[]]);
    const b = make(() => {
      throw new Error('no template');
    });
    b.c.refresh();
    expect(b.values).toEqual([[]]);
  });
});
