/*
 * Copyright (c) 2022-2026 Cumulocity GmbH.
 *
 * SPDX-License-Identifier: Apache-2.0
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *
 * @authors Christof Strack
 */

import { ChangeDetectorRef, ElementRef, SimpleChange } from '@angular/core';
import { fakeAsync, flushMicrotasks, TestBed } from '@angular/core/testing';
import { FormControl } from '@angular/forms';
import { SelectableItem, SelectKeyboardService } from '@c8y/ngx-components';
import { Subject } from 'rxjs';
import { CustomSelectComponent } from './custom-select.component';

/** The view children the template would normally provide. */
interface ViewInternals {
  searchControl: ElementRef<{ value: string; focus: () => void }>;
  dropdown: { show: () => void; hide: () => void };
  list: unknown;
}

describe('CustomSelectComponent', () => {
  let keyboard: jasmine.SpyObj<SelectKeyboardService>;
  let component: CustomSelectComponent;
  let input: { value: string; focus: jasmine.Spy };
  let dropdown: { show: jasmine.Spy; hide: jasmine.Spy };
  let changed: jasmine.Spy;
  const a: SelectableItem = { label: 'A', value: 'a' };
  const b: SelectableItem = { label: 'B', value: 'b' };
  const c: SelectableItem = { label: 'C', value: 'c' };

  beforeEach(() => {
    keyboard = jasmine.createSpyObj<SelectKeyboardService>('SelectKeyboardService', ['register$', 'unregister']);
    TestBed.configureTestingModule({
      providers: [{ provide: ChangeDetectorRef, useValue: jasmine.createSpyObj<ChangeDetectorRef>('cdr', ['markForCheck']) }]
    });
    component = TestBed.runInInjectionContext(() => new CustomSelectComponent(keyboard));
    input = { value: 'typed', focus: jasmine.createSpy('focus') };
    dropdown = { show: jasmine.createSpy('show'), hide: jasmine.createSpy('hide') };
    const internals = component as unknown as ViewInternals;
    internals.searchControl = { nativeElement: input } as ElementRef<typeof input>;
    internals.dropdown = dropdown;
    component.items = [a, b, c];
    changed = jasmine.createSpy('onChange');
    component.registerOnChange(changed);
  });

  describe('items and selection input', () => {
    it('turns plain strings into label/value items', () => {
      component.items = ['x', 'y'];
      expect(component.items).toEqual([
        { label: 'x', value: 'x' },
        { label: 'y', value: 'y' }
      ]);
    });

    it('resolves a selection against the known items by value and drops unknown ones', () => {
      component.selected = ['b', { label: 'ignored', value: 'zzz' }, 'c'];
      expect(component.selected).toEqual([b, c]);
    });

    it('accepts a single value as well as an array', () => {
      component.selected = 'a';
      expect(component.selected).toEqual([a]);
    });

    it('configures the keyboard service from canSelectWithSpace', () => {
      expect(keyboard.options).toEqual({
        emptyInput: true,
        keyboardSearch: true,
        spaceSelect: true,
        noMatchHighlightFirst: false
      });
      component.ngOnChanges({ canSelectWithSpace: new SimpleChange(true, false, false) });
      expect(keyboard.options.spaceSelect).toBeFalse();
      component.ngOnChanges({ other: new SimpleChange(1, 2, false) });
      expect(keyboard.options.spaceSelect).toBeFalse();
    });
  });

  describe('single select', () => {
    it('replaces the selection, preselects it and notifies form and listeners', () => {
      const emitted: SelectableItem[] = [];
      component.onSelect.subscribe(i => emitted.push(i));

      component.select(a);
      component.select(b);

      expect(component.selected).toEqual([b]);
      expect(component.preselectedItem).toBe(b);
      expect(changed.calls.allArgs()).toEqual([[a], [b]]);
      expect(emitted).toEqual([a, b]);
    });

    it('works without a registered form callback', () => {
      const bare = TestBed.runInInjectionContext(() => new CustomSelectComponent(keyboard));
      bare.items = [a];
      expect(() => bare.select(a)).not.toThrow();
      expect(bare.selected).toEqual([a]);
    });
  });

  describe('multi select', () => {
    beforeEach(() => (component.multi = true));

    it('adds items and reports the whole array', () => {
      component.select(a);
      component.select(b);

      expect(component.selected).toEqual([a, b]);
      expect(changed.calls.mostRecent().args[0]).toEqual([a, b]);
    });

    it('toggles an already selected item off', () => {
      const deselected: SelectableItem[] = [];
      component.onDeselect.subscribe(i => deselected.push(i));
      component.select(a);
      component.select(b);

      component.select(a);

      expect(component.selected).toEqual([b]);
      expect(deselected).toEqual([a]);
    });

    it('insideClick follows multi after content init unless set explicitly', () => {
      component.projectedSelectableItems = { length: 0, forEach: () => undefined } as never;
      component.ngAfterContentInit();
      expect(component.insideClick).toBeTrue();
    });
  });

  describe('deselect', () => {
    it('finds the item by deep equality when the reference differs', () => {
      component.multi = true;
      component.select(a);

      component.deselect({ label: 'A', value: 'a' });

      expect(component.selected).toEqual([]);
    });

    it('ignores an item that is not selected', () => {
      const deselected = jasmine.createSpy('deselected');
      component.onDeselect.subscribe(deselected);
      component.select(a);
      changed.calls.reset();

      component.deselect(b);

      expect(component.selected).toEqual([a]);
      expect(changed).not.toHaveBeenCalled();
      expect(deselected).not.toHaveBeenCalled();
    });

    it('clears the preselected item', () => {
      component.select(a);
      component.deselect(a);
      expect(component.preselectedItem).toBeNull();
      expect(changed).toHaveBeenCalledWith(undefined);
    });
  });

  describe('deselectAll', () => {
    it('clears selection and search text, closes the dropdown and tells the form', () => {
      const deselected = jasmine.createSpy('deselected');
      component.onDeselect.subscribe(deselected);
      component.multi = true;
      component.select(a);
      component.select(b);

      component.deselectAll();

      expect(component.selected).toEqual([]);
      expect(input.value).toBe('');
      expect(dropdown.hide).toHaveBeenCalled();
      expect(changed.calls.mostRecent().args[0]).toEqual([]);
      expect(deselected).toHaveBeenCalledTimes(1);
    });

    it('does nothing when nothing is selected', () => {
      component.deselectAll();
      expect(dropdown.hide).not.toHaveBeenCalled();
      expect(input.value).toBe('typed');
      expect(changed).not.toHaveBeenCalled();
    });
  });

  describe('ControlValueAccessor and validation', () => {
    it('writeValue selects the item, ignores empty values', () => {
      component.writeValue(b);
      expect(component.selected).toEqual([b]);
      component.writeValue(null);
      expect(component.selected).toEqual([b]);
    });

    it('setDisabledState disables the select', () => {
      component.setDisabledState(true);
      expect(component.disabled).toBeTrue();
      component.setDisabledState(false);
      expect(component.disabled).toBeFalse();
    });

    it('doBlur clears focus and marks the control touched', () => {
      const touched = jasmine.createSpy('touched');
      component.registerOnTouched(touched);
      component.searchHasFocus = true;

      component.doBlur();

      expect(component.searchHasFocus).toBeFalse();
      expect(touched).toHaveBeenCalledTimes(1);
    });

    it('doBlur works without a touched callback', () => {
      component.searchHasFocus = true;
      expect(() => component.doBlur()).not.toThrow();
      expect(component.searchHasFocus).toBeFalse();
    });

    it('doFocus opens the dropdown and flags focus on the next microtask', fakeAsync(() => {
      component.doFocus();
      expect(dropdown.show).toHaveBeenCalled();
      expect(component.searchHasFocus).toBeFalse();
      flushMicrotasks();
      expect(component.searchHasFocus).toBeTrue();
    }));

    it('validates required against empty values only', () => {
      expect(component.validate(new FormControl(null))).toBeNull();
      component.required = true;
      expect(component.validate(new FormControl(null))).toEqual({ required: true });
      expect(component.validate(new FormControl([]))).toEqual({ required: true });
      expect(component.validate(new FormControl(a))).toBeNull();
      expect(component.validate(new FormControl([a]))).toBeNull();
    });
  });

  describe('dropdown events', () => {
    it('onShown focuses the search input', () => {
      component.onShown();
      expect(input.focus).toHaveBeenCalled();
    });

    it('onHidden clears the search text and the typeahead preselection', () => {
      component.select(a);
      component.onHidden();
      expect(input.value).toBe('');
      expect(component.preselectedItem).toBeNull();
    });

    it('open and close delegate to the dropdown', () => {
      component.open();
      component.close();
      expect(dropdown.show).toHaveBeenCalled();
      expect(dropdown.hide).toHaveBeenCalled();
    });
  });

  describe('keyboard registration and teardown', () => {
    it('tracks the preselected item from keyboard navigation and clears it for -1', () => {
      const index$ = new Subject<number>();
      keyboard.register$.and.returnValue(index$);
      component.ngAfterViewInit();

      index$.next(1);
      expect(component.preselectedItem).toBe(b);
      index$.next(-1);
      expect(component.preselectedItem).toBeNull();
    });

    it('adds projected items and unregisters the keyboard service on destroy', () => {
      const index$ = new Subject<number>();
      keyboard.register$.and.returnValue(index$);
      component.ngAfterViewInit();
      const projected = [{ label: 'P', value: 'p', templateRef: 'tpl' }];
      component.projectedSelectableItems = {
        length: 1,
        forEach: (fn: (i: unknown) => void) => projected.forEach(fn)
      } as never;
      component.ngAfterContentInit();
      expect(component.items.map(i => i.value)).toEqual(['a', 'b', 'c', 'p']);

      component.ngOnDestroy();
      index$.next(0);

      expect(keyboard.unregister).toHaveBeenCalled();
      expect(component.preselectedItem).withContext('subscription ended').toBeUndefined();
    });
  });
});
