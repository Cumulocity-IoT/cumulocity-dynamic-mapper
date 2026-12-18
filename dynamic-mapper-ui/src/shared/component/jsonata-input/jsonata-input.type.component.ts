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

import { ChangeDetectionStrategy, Component, NgZone, OnDestroy, OnInit, ViewEncapsulation, inject, signal } from '@angular/core';
import { FormControl, FormsModule, ReactiveFormsModule } from '@angular/forms';
import { EditorComponent, loadMonacoEditor } from '@c8y/ngx-components/editor';
import { FieldType } from '@ngx-formly/core';
import { TranslateService } from '@ngx-translate/core';
import type * as Monaco from 'monaco-editor';
import {
  JSONATA_LANGUAGE_ID,
  JSONATA_MARKER_OWNER,
  enableMapperFunctions,
  findParseError,
  registerJsonataLanguage,
  registerPathCompletion,
  toMarker
} from './jsonata-language';

const MIN_HEIGHT = 34;
const MAX_HEIGHT = 150;

/**
 * Formly field type `d11r-jsonata-input`: a compact Monaco editor for a JSONata expression.
 *
 * Adds syntax highlighting, function completion with signatures, hover help, completion of the
 * property names of a template, and syntax errors marked at their position while typing.
 * The value is a plain string, so the field replaces `d11r-input` without changes to the model.
 *
 * Optional field props:
 * - `readonly: true`: shows the expression without letting the user change it.
 * - `readonlyMessage`: shown instead of Monaco's own message when the user tries to edit a read-only field.
 * - `templateProvider: () => unknown`: returns the JSON template whose keys are offered as path completion.
 * - `editorReady: (editor) => void`: called once with the Monaco editor, e.g. to insert text at the cursor.
 */
@Component({
  selector: 'd11r-formly-field-d11r-jsonata-input',
  template: `
    <div class="form-control d11r-jsonata-input" [attr.data-cy]="props.attributes?.['data-cy']" [class.is-invalid]="showError" [class.is-disabled]="formControl.disabled">
      @if (isEmpty() && props.placeholder) {
        <span class="d11r-jsonata-placeholder" [textContent]="props.placeholder"></span>
      }
      <c8y-editor
        [attr.data-cy]="'dm-jsonata-editor-' + key"
        [editorOptions]="editorOptions"
        [style.height.px]="height()"
        (editorInit)="onEditorInit($event)"
      ></c8y-editor>
    </div>
  `,
  styles: [
    `
      .d11r-jsonata-input {
        position: relative;
        padding: 0;
        height: auto;
        overflow: hidden;
        /* Explicit, so the field reads as an input even where the theme styles .form-control without a frame. */
        border: 1px solid var(--c8y-form-control-border-color, #8a94a3);
        border-radius: 2px;
        background: var(--c8y-form-control-background, #fff);
      }
      .d11r-jsonata-input:hover {
        border-color: var(--c8y-form-control-border-color-hover, #5b6573);
      }
      .d11r-jsonata-input:focus-within {
        border-color: var(--c8y-brand-primary, #1776bf);
        box-shadow: 0 0 0 1px var(--c8y-brand-primary, #1776bf);
      }
      .d11r-jsonata-input.is-invalid {
        border-color: var(--c8y-state-danger, #d5167f);
      }
      .d11r-jsonata-input.is-disabled {
        opacity: 0.7;
      }
      .d11r-jsonata-input c8y-editor {
        display: block;
        width: 100%;
      }
      .d11r-jsonata-placeholder {
        position: absolute;
        top: 8px;
        left: 8px;
        right: 6px;
        z-index: 1;
        pointer-events: none;
        overflow: hidden;
        white-space: nowrap;
        text-overflow: ellipsis;
        font-size: 12px;
        opacity: 0.6;
      }
    `
  ],
  encapsulation: ViewEncapsulation.None,
  changeDetection: ChangeDetectionStrategy.OnPush,
  standalone: true,
  imports: [FormsModule, ReactiveFormsModule, EditorComponent]
})
export class JsonataInputTypeComponent extends FieldType implements OnInit, OnDestroy {
  private readonly zone = inject(NgZone);
  private readonly translateService = inject(TranslateService);
  private readonly JSONATA = require('jsonata');
  private readonly disposables: Monaco.IDisposable[] = [];

  readonly height = signal(MIN_HEIGHT);
  readonly isEmpty = signal(true);

  editorOptions: Monaco.editor.IStandaloneEditorConstructionOptions = {
    language: JSONATA_LANGUAGE_ID,
    minimap: { enabled: false },
    lineNumbers: 'off',
    glyphMargin: false,
    folding: false,
    lineDecorationsWidth: 6,
    lineNumbersMinChars: 0,
    renderLineHighlight: 'none',
    overviewRulerLanes: 0,
    hideCursorInOverviewRuler: true,
    overviewRulerBorder: false,
    scrollBeyondLastLine: false,
    scrollbar: { vertical: 'auto', horizontal: 'hidden', alwaysConsumeMouseWheel: false },
    wordWrap: 'on',
    fontSize: 12,
    automaticLayout: true,
    // Suggestion and hover widgets are drawn outside the one-line host instead of being clipped by it.
    fixedOverflowWidgets: true,
    padding: { top: 8, bottom: 8 },
    contextmenu: false,
    quickSuggestions: { other: true, comments: false, strings: false },
    suggestOnTriggerCharacters: true
  };

  ngOnInit(): void {
    // `props.readonly` shows the expression, with its highlighting, without letting it be edited.
    // Set once, before the editor is created: a new options object on every check would rebuild it.
    if (this.props['readonly']) {
      const hint = this.props['readonlyMessage'] as string | undefined;
      this.editorOptions = {
        ...this.editorOptions,
        readOnly: true,
        domReadOnly: true,
        // Replaces Monaco's "Cannot edit in read-only editor" with where the expression can be edited.
        readOnlyMessage: { value: hint ? this.translateService.instant(hint) : '' },
        cursorWidth: 0
      };
    }
  }

  async onEditorInit(editor: Monaco.editor.IStandaloneCodeEditor): Promise<void> {
    const model = editor.getModel();
    // The same Monaco instance the c8y editor created the model with; another copy has its own language registry.
    const monaco = await loadMonacoEditor();
    await registerJsonataLanguage(monaco);
    if (!model || model.isDisposed()) {
      return;
    }
    monaco.editor.setModelLanguage(model, JSONATA_LANGUAGE_ID);
    // `props.mapperFunctions` marks the one field where the backend provides the Dynamic Mapper's own functions
    // (the inbound execution filter). Everywhere else they would fail at runtime, so they are not offered.
    if (this.props['mapperFunctions']) {
      enableMapperFunctions(model);
    }

    // The form control and the editor are synchronized here, not through the editor's own value accessor:
    // that one calls `setValue` on every write, also with the text the editor already shows, and each
    // call resets the cursor to the start (and the undo history), which happened a moment after every
    // keystroke once the host echoed the value back into the form.
    let applyingExternalValue = false;
    const control = this.formControl;

    const validate = () => {
      const value = model.getValue();
      this.isEmpty.set(value.length === 0);
      const error = findParseError((expression) => this.JSONATA(expression), value);
      monaco.editor.setModelMarkers(
        model,
        JSONATA_MARKER_OWNER,
        error ? [toMarker(error, value, monaco.MarkerSeverity.Error)] : []
      );
    };

    const showControlValue = () => {
      if (model.isDisposed()) return;
      const value = control.value ?? '';
      if (value === model.getValue()) return;
      applyingExternalValue = true;
      try {
        // A different value came from outside (another step, selecting a substitution): show it.
        model.setValue(String(value));
      } finally {
        applyingExternalValue = false;
      }
    };

    const applyReadOnly = () =>
      editor.updateOptions({ readOnly: control.disabled || !!this.props['readonly'] });

    showControlValue();
    applyReadOnly();
    validate();
    (this.props['editorReady'] as ((e: Monaco.editor.IStandaloneCodeEditor) => void) | undefined)?.(editor);

    const controlSubscription = control.valueChanges.subscribe(() => {
      showControlValue();
    });
    // `setValue(v, { emitEvent: false })` (how a step shows a filter it computed) does not emit valueChanges
    // but still calls the view callbacks. Without this the editor kept its old, e.g. empty, text.
    // Angular has no way to unregister a view callback: drop the reference on teardown so the destroyed editor
    // (and its Monaco model) is not retained and later `setValue()` calls do nothing for it.
    const viewCallbacks = (control as unknown as { _onChange?: unknown[] })._onChange;
    let onViewUpdate: (() => void) | null = showControlValue;
    const viewCallback = () => onViewUpdate?.();
    (control as FormControl).registerOnChange(viewCallback);
    const statusSubscription = control.statusChanges.subscribe(applyReadOnly);

    const templateProvider = this.props['templateProvider'] as (() => unknown) | undefined;
    this.disposables.push(
      model.onDidChangeContent(() =>
        this.zone.run(() => {
          validate();
          if (applyingExternalValue) return;
          const value = model.getValue();
          if (value !== (control.value ?? '')) {
            control.setValue(value);
            control.markAsDirty();
            control.markAsTouched();
          }
        })
      ),
      {
        dispose: () => {
          onViewUpdate = null;
          const index = viewCallbacks?.indexOf(viewCallback) ?? -1;
          if (index >= 0) viewCallbacks?.splice(index, 1);
        }
      },
      { dispose: () => controlSubscription.unsubscribe() },
      { dispose: () => statusSubscription.unsubscribe() },
      editor.onDidContentSizeChange((e) =>
        this.zone.run(() => this.height.set(Math.min(Math.max(e.contentHeight, MIN_HEIGHT), MAX_HEIGHT)))
      ),
      { dispose: () => monaco.editor.setModelMarkers(model, JSONATA_MARKER_OWNER, []) }
    );
    if (templateProvider) {
      this.disposables.push(
        registerPathCompletion(monaco, model, () => {
          try {
            return templateProvider();
          } catch {
            // Template in text mode and not valid JSON right now: no suggestions.
            return undefined;
          }
        })
      );
    }
  }

  ngOnDestroy(): void {
    this.disposables.splice(0).forEach((d) => d.dispose());
  }
}
