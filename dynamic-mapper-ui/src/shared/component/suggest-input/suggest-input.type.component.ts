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
 */

import { ChangeDetectionStrategy, Component, signal } from '@angular/core';
import { ReactiveFormsModule } from '@angular/forms';
import { FieldType, FormlyModule } from '@ngx-formly/core';

let nextId = 0;

/**
 * Formly field type `d11r-suggest-input`: a text input that offers values from a list as the user types,
 * but accepts any text.
 *
 * Field prop `suggestions: () => string[]` is read each time the field gets focus, so the list follows
 * data that changes while the form is open (for example the source template).
 */
@Component({
  selector: 'd11r-formly-field-d11r-suggest-input',
  template: `
    <input
      type="text"
      class="form-control"
      [formControl]="formControl"
      [formlyAttributes]="field"
      [required]="props.required"
      [attr.list]="listId"
      autocomplete="off"
      [class.is-invalid]="showError"
      (focus)="refresh()"
    />
    <datalist [id]="listId">
      @for (option of suggested(); track option) {
        <option [value]="option"></option>
      }
    </datalist>
  `,
  changeDetection: ChangeDetectionStrategy.OnPush,
  standalone: true,
  imports: [ReactiveFormsModule, FormlyModule]
})
export class SuggestInputTypeComponent extends FieldType {
  readonly listId = `d11r-suggest-${nextId++}`;
  readonly suggested = signal<string[]>([]);

  refresh(): void {
    const provider = this.props['suggestions'] as (() => string[]) | undefined;
    try {
      this.suggested.set(provider?.() ?? []);
    } catch {
      this.suggested.set([]);
    }
  }
}
