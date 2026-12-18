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
import { ChangeDetectionStrategy, ChangeDetectorRef, Component, ElementRef, EventEmitter, inject, OnDestroy, Output, Injector, viewChild, input, effect, untracked } from '@angular/core';
import { afterNextRenderInZone } from '../../shared/misc/after-render';
import { FormGroup } from '@angular/forms';
import { Alert, AlertService, CoreModule } from '@c8y/ngx-components';
import { gettext } from '@c8y/ngx-components/gettext';
import { FormlyFieldConfig } from '@ngx-formly/core';
import { Subject, takeUntil } from 'rxjs';
import { debounceTime, distinctUntilChanged, map } from 'rxjs/operators';
import {
  ContentChanges,
  Feature,
  isJsonObject,
  JsonEditorComponent,
  JsonEditorOptions,
  JsonObject,
  JsonSchema,
  Mapping,
  StepperConfiguration,
  Template
} from '../../shared';
import {
  checkTransformationType,
  isCodeOrExtensionTransformation,
  tryGetLiveEditorContent,
  validateProtectedFields
} from '../../shared/mapping/util';
import { StepperViewModel } from '../editor-base/stepper-view.model';
import { CommonModule } from '@angular/common';
import { MappingStepperService } from '../service/mapping-stepper.service';
import { PROTECTED_TOKENS } from '../../shared/mapping/processor/processor.model';
import { PopoverModule } from 'ngx-bootstrap/popover';

/** What is wrong with the user's last edit of a template. */
export interface TemplateIssues {
  protectedFieldsChanged: boolean;
  arrayNeedsSmartFunction: boolean;
}

const NO_TEMPLATE_ISSUES: TemplateIssues = { protectedFieldsChanged: false, arrayNeedsSmartFunction: false };

/** The few Monaco editor methods the filter expression editor needs; the range is handed back to Monaco untouched. */
interface FilterEditor {
  executeEdits(source: string, edits: { range: unknown; text: string; forceMoveMarkers: boolean }[]): unknown;
  getSelection(): unknown;
  focus(): void;
}

@Component({
  selector: 'd11r-mapping-template-step',
  templateUrl: './mapping-template-step.component.html',
  styleUrls: ['../../shared/mapping/mapping.style.css'],
  styles: [`
    .d11r-filter-preview {
      display: flex; align-items: flex-start; flex-wrap: wrap; gap: 6px;
      margin: 6px 0 4px 8px; min-height: 20px; font-size: 12px;
    }
    .d11r-filter-preview code {
      min-width: 0; max-width: 100%; max-height: 6em; overflow: auto;
      white-space: pre-wrap; overflow-wrap: anywhere;
    }
    /* Both columns stretch to the taller one, so an empty panel fills the height of the editor
       next to it, and shrinks to a compact block when neither side has an editor. */
    .tpl-col { display: flex; flex-direction: column; min-width: 0; }
    .tpl-empty {
      flex: 1 1 auto;
      min-height: 120px;
      display: flex; flex-direction: column; align-items: center; justify-content: center;
      gap: 4px; padding: 16px; text-align: center;
      border: 1px dashed var(--c8y-root-component-border-color, #cfd4d9);
      border-radius: 4px;
      color: var(--c8y-root-component-text-color-muted, #6c757d);
    }
    .tpl-empty .tpl-empty-title { font-weight: 500; color: var(--c8y-root-component-color-default, inherit); }
    .tpl-empty .tpl-empty-text { font-size: 12px; max-width: 420px; }
    .tpl-transport {
      margin-top: 16px; padding: 8px 12px;
      border: 1px solid var(--c8y-root-component-border-color, #cfd4d9);
      border-left: 3px solid var(--c8y-brand-primary, #1776bf);
      border-radius: 4px;
    }
    .tpl-transport-title { font-weight: 500; }
    .tpl-transport-hint { font-size: 12px; color: var(--c8y-root-component-text-color-muted, #6c757d); }
    .tpl-transport-list { display: grid; grid-template-columns: max-content minmax(0, 1fr); gap: 4px 16px; margin: 8px 0 0; }
    .tpl-transport-list dd { margin: 0; word-break: break-all; }
    .tpl-transport-list dt { font-weight: normal; }
  `],
  standalone: true,
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [CoreModule, CommonModule, PopoverModule,JsonEditorComponent]
})
export class MappingTemplateStepComponent implements OnDestroy {
  private readonly injector = inject(Injector);
  // ─── Inputs ───────────────────────────────────────────────────────────────
  readonly mapping = input<Mapping>();
  readonly stepperConfiguration = input<StepperConfiguration>();
  readonly feature = input<Feature>();
  readonly sourceSystem = input<string>();
  readonly targetSystem = input<string>();
  readonly sourceTemplate = input<Template | undefined>();
  readonly targetTemplate = input<Template | undefined>();
  readonly editorOptionsSourceTemplate = input<JsonEditorOptions>();
  readonly editorOptionsTargetTemplate = input<JsonEditorOptions>();
  readonly stepperViewModel = input<StepperViewModel>();
  readonly templateForm = input<FormGroup>();
  readonly schemaSource = input<JsonSchema | undefined>();
  readonly schemaTarget = input<JsonSchema | undefined>();
  /** filterFormly stays on the parent (CDK stepper uses it as [stepControl]) */
  readonly filterFormly = input<FormGroup>();
  readonly filterFormlyFields = input<FormlyFieldConfig[]>();

  // ─── Outputs ──────────────────────────────────────────────────────────────
  /** Emits the new computed target template when "Reset to default" is clicked */
  @Output() targetTemplateChange = new EventEmitter<Template>();
  /** The filter expression the user set; the host owns the mapping and applies it. */
  @Output() filterMappingChange = new EventEmitter<string>();

  // ─── Internal state ────────────────────────────────────────────────────────
  filterModel: { filterMapping?: string; filterExpression?: { result: string; resultType: string; valid: boolean } } = {};
  /** Why the user's last edit of the source template is not accepted; drives the warning below the editors. */
  sourceIssues: TemplateIssues = NO_TEMPLATE_ISSUES;
  selectedPathFilterFilterMapping: string;
  /** The Monaco editor of the filter field, set by the field once it is created. */
  private filterEditor?: FilterEditor;
  /** _IDENTITY_/_TOPIC_LEVEL_/_CONTEXT_DATA_ are only relevant for the Transformation step; hide them here by default. */
  showSourceMetadata = false;
  showTargetMetadata = false;
  /**
   * Whether the respective template actually carries metadata to toggle. Code- and
   * extension-based transformations never get metadata injected (see expandExternalTemplate /
   * expandC8YTemplate), so the toggle would be a no-op there and is hidden rather than shown
   * doing nothing — matching how the neighbouring "Reset to default" button is handled.
   */
  hasSourceMetadata = false;
  hasTargetMetadata = false;
  readonly metadataHelpText = `Metadata fields (<code>_IDENTITY_</code>, <code>_TOPIC_LEVEL_</code>,
    <code>_CONTEXT_DATA_</code>) identify the target device and carry topic/context information.
    They are not needed to author the templates here - use the Transformation step to build substitutions
    from them. Edits made while they are hidden are preserved.`;
  displayedSourceTemplate: Template | undefined;
  displayedTargetTemplate: Template | undefined;
  /**
   * Transport fields observed on the message this mapping was created from (e.g. a Kafka record
   * key), shown read-only below the source editor. Only populated for code/extension
   * transformations: those receive the fields via `msg.transportFields` instead of inside the
   * payload, so — unlike `_CONTEXT_DATA_` for JSONata — they never appear in the source template
   * and would otherwise be invisible to the author.
   */
  private filterFormlySubscribed = false;
  private pendingFilterMapping: string | undefined;
  /**
   * Bumped whenever the step adopts a filter from the host. A debounced edit or a running evaluation that
   * started under an older value is stale and must not restore its expression or emit it.
   */
  private filterEpoch = 0;
  private typedFilterEpoch = 0;
  private destroyed = false;
  sampleTransportFields: { name: string; value: string; accessor: string }[] = [];
  private readonly destroy$ = new Subject<void>();

  // ─── ViewChild refs (public so tests can reach them if needed) ─────────────
  readonly editorSourceStepTemplate = viewChild<JsonEditorComponent>('editorSourceStepTemplate');

  readonly editorTargetStepTemplate = viewChild<JsonEditorComponent>('editorTargetStepTemplate');


  // ─── Services ──────────────────────────────────────────────────────────────
  private readonly stepperService = inject(MappingStepperService);
  private readonly alertService = inject(AlertService);
  private readonly cdr = inject(ChangeDetectorRef);

  /** False while the user's last template edit is not accepted (see {@link sourceIssues}); only this step shows it. */
  contentChangeValid = true;

  private computeSampleTransportFields(): { name: string; value: string; accessor: string }[] {
    const fields = this.stepperConfiguration()?.sampleTransportFields;
    if (!fields || !isCodeOrExtensionTransformation(this.mapping()?.transformationType)) {
      return [];
    }
    return Object.entries(fields)
      .filter(([, value]) => value !== null && value !== undefined && value !== '')
      .map(([name, value]) => ({
        name,
        value,
        // names such as "header.tenant" are not valid property names, so they need bracket access
        accessor: /^[A-Za-z_$][\w$]*$/.test(name) ? `msg.transportFields.${name}` : `msg.transportFields["${name}"]`
      }));
  }

  // ─── Lifecycle ─────────────────────────────────────────────────────────────

  constructor() {
    // These effects replace `ngOnChanges`: each runs when its input is bound to a new value, in the
    // order the old method handled them, and before the step's template is checked.
    effect(() => {
      this.stepperConfiguration();
      this.mapping();
      untracked(() => {
        this.sampleTransportFields = this.computeSampleTransportFields();
      });
    });

    effect(() => {
      const filterFormly = this.filterFormly();
      untracked(() => {
        if (!filterFormly) {
          this.filterFormlySubscribed = false;
          return;
        }
        // Subscribe once when the parent first provides it.
        if (!this.filterFormlySubscribed) {
          this.filterFormlySubscribed = true;
          this.subscribeToFilterFormly(filterFormly);
        }
      });
    });

    // The filter can change while this step lives on: the stepper renders the step once and keeps it across all
    // steps, and General settings write the same expression. (The unified editor creates the step anew per tab, so
    // it reads the filter on creation.) Follow the host, or the field keeps showing what it had on first render.
    effect(() => {
      const filterMapping = this.mapping()?.filterMapping ?? '';
      untracked(() => this.followHostFilterMapping(filterMapping));
    });

    // The execution filter field offers the property names of the source template as completion. The
    // provider reads the live editor content on every request, so it follows the template as it is edited.
    effect(() => {
      const props = this.filterFormlyFields()?.[0]?.fieldGroup?.[0]?.props;
      if (props) {
        props['templateProvider'] = () => this.getSourceTemplate() ?? this.sourceTemplate();
        props['editorReady'] = (editor: FilterEditor) =>
          (this.filterEditor = editor);
      }
    });

    effect(() => {
      const sourceTemplate = this.sourceTemplate();
      untracked(() => {
        // When the parent expands templates and propagates a non-null sourceTemplate, evaluate
        // the filter expression immediately.  This covers the CDK-stepper lazy-render case where
        // templateStepRef is null when handleSelectTemplatesStep fires, so the parent's direct
        // call was a no-op and the debounced subscription hadn't fired yet.
        const filterMapping = this.mapping()?.filterMapping;
        if (sourceTemplate && filterMapping) {
          // Pass the new input explicitly: the editor, if it exists already, still holds the previous
          // content here, so reading it would evaluate against a stale (possibly empty) template.
          this.updateFilterExpressionResult(filterMapping, sourceTemplate);
        }
        this.displayedSourceTemplate = this.computeDisplayedTemplate(sourceTemplate, this.showSourceMetadata);
        this.hasSourceMetadata = this.containsMetadata(sourceTemplate);
      });
    });

    effect(() => {
      const targetTemplate = this.targetTemplate();
      untracked(() => {
        this.displayedTargetTemplate = this.computeDisplayedTemplate(targetTemplate, this.showTargetMetadata);
        this.hasTargetMetadata = this.containsMetadata(targetTemplate);
      });
    });
  }

  /** Shows a filter that the host changed (not typed here): the field, and its evaluation result. */
  private followHostFilterMapping(filterMapping: string): void {
    // Before the form is provided, subscribeToFilterFormly pre-populates the model from the mapping
    if (!this.filterFormlySubscribed) return;
    if ((this.filterModel.filterMapping ?? '') === filterMapping) return;
    // What this step still holds from typing is older than what the host has now
    this.pendingFilterMapping = undefined;
    this.filterEpoch++;
    const control = this.filterFormly()?.get('filterMapping');
    if (!filterMapping) {
      this.filterModel = { filterMapping: '' };
      control?.setValue('', { emitEvent: false });
      control?.setErrors(null);
    } else {
      this.filterModel = { ...this.filterModel, filterMapping };
      control?.setValue(filterMapping, { emitEvent: false });
      // Without a source template the evaluation would only fail; the source template effect runs it once there is one
      const template = this.sourceTemplate();
      if (template) void this.updateFilterExpressionResult(filterMapping, template);
    }
    this.cdr.markForCheck();
  }

  private subscribeToFilterFormly(filterFormly: FormGroup): void {
    // Pre-populate filterModel so Formly shows the existing expression on first render.
    if (this.mapping()?.filterMapping) {
      this.filterModel = { ...this.filterModel, filterMapping: this.mapping().filterMapping };
    }
    // Subscribe at GROUP level: the filterMapping FormControl does not exist yet here
    // (Formly creates it during template rendering, which runs after this).
    // Using filterFormly.valueChanges (always available) and extracting filterMapping
    // avoids the silent no-op that occurred with the optional-chained control access.
    const filterValues$ = filterFormly.valueChanges.pipe(
      map((v: { filterMapping?: string } | null) => v?.filterMapping as string),
      takeUntil(this.destroy$)
    );
    // The newest text the user typed that the debounced evaluation below has not handled yet. The editor
    // destroys this step when the user leaves the tab, so ngOnDestroy hands it to the host instead of
    // losing an edit made within the debounce window.
    filterValues$.subscribe(path => {
      this.pendingFilterMapping = path;
      this.typedFilterEpoch = this.filterEpoch;
    });
    filterValues$.pipe(
      debounceTime(500),
      distinctUntilChanged()
    ).subscribe(path => {
      // The host changed the filter after this was typed: the typed text is outdated
      if (this.typedFilterEpoch !== this.filterEpoch) return;
      this.pendingFilterMapping = undefined;
      if (path) this.updateFilterExpressionResult(path);
    });
    // A filter that was set before this step opened (Message Explorer prefill, existing
    // mapping) is not announced by valueChanges. If the evaluations above ran before the
    // source template had content they left no result, so try once more after first render.
    afterNextRenderInZone(this.injector, () => {
      const prefilled = this.mapping()?.filterMapping;
      if (prefilled && !this.filterModel.filterExpression?.resultType) {
        void this.updateFilterExpressionResult(prefilled, this.sourceTemplate());
      }
    });
  }

  /**
   * The source template as the user currently has it, hidden metadata keys included. The editor
   * only holds the displayed template (metadata stripped while hidden), so reading it directly
   * would drop `_IDENTITY_`/`_TOPIC_LEVEL_`/`_CONTEXT_DATA_` from whatever the host stores.
   * `undefined` while the editor does not exist (step not rendered, or still being created).
   */
  getSourceTemplate(): Template | undefined {
    return this.currentTemplate(this.editorSourceStepTemplate(), this.sourceTemplate(), this.showSourceMetadata);
  }

  /** The target-side counterpart of {@link getSourceTemplate}. */
  getTargetTemplate(): Template | undefined {
    return this.currentTemplate(this.editorTargetStepTemplate(), this.targetTemplate(), this.showTargetMetadata);
  }

  /**
   * The editor itself is the single source of truth for what the user has typed: the library's
   * own change event does not fire for every edit path, so nothing mirrors it here.
   */
  private currentTemplate(editor: JsonEditorComponent | undefined, full: Template | undefined, showMetadata: boolean): Template | undefined {
    const live = tryGetLiveEditorContent(editor);
    if (live === undefined) return undefined;
    return showMetadata ? live : this.restoreMetadataKeys(live, full);
  }

  /** True when the template carries at least one metadata token that the toggle could hide. */
  private containsMetadata(template: Template | undefined): boolean {
    if (!template || typeof template !== 'object' || Array.isArray(template)) {
      return false;
    }
    return PROTECTED_TOKENS.some(token => token in template);
  }

  ngOnDestroy(): void {
    // Outputs are still connected while ngOnDestroy runs, so the host receives the edit.
    const pending = this.pendingFilterMapping;
    if (pending !== undefined && pending !== this.mapping()?.filterMapping) {
      this.filterMappingChange.emit(pending);
    }
    this.pendingFilterMapping = undefined;
    this.destroyed = true;
    this.destroy$.next();
    this.destroy$.complete();
  }

  // ─── Metadata visibility ────────────────────────────────────────────────────

  toggleSourceMetadataVisibility(): void {
    this.showSourceMetadata = !this.showSourceMetadata;
    this.displayedSourceTemplate = this.computeDisplayedTemplate(this.sourceTemplate(), this.showSourceMetadata);
  }

  toggleTargetMetadataVisibility(): void {
    this.showTargetMetadata = !this.showTargetMetadata;
    this.displayedTargetTemplate = this.computeDisplayedTemplate(this.targetTemplate(), this.showTargetMetadata);
  }

  private computeDisplayedTemplate(template: Template | undefined, showMetadata: boolean): Template | undefined {
    return showMetadata ? template : this.stripMetadataKeys(template);
  }

  private stripMetadataKeys(template: Template | undefined): Template | undefined {
    if (!template || typeof template !== 'object' || Array.isArray(template)) {
      return template;
    }
    const result: JsonObject = { ...template };
    PROTECTED_TOKENS.forEach(token => delete result[token]);
    return result;
  }

  /** Restores top-level metadata keys stripped for display so they are never lost on save. */
  private restoreMetadataKeys(updated: Template | undefined, full: Template | undefined): Template | undefined {
    if (!updated || typeof updated !== 'object' || Array.isArray(updated)) {
      return updated;
    }
    if (!full || typeof full !== 'object') {
      return updated;
    }
    const merged = { ...updated };
    PROTECTED_TOKENS.forEach(token => {
      if (token in full && !(token in merged)) {
        merged[token] = full[token];
      }
    });
    return merged;
  }

  // ─── Filter expression ─────────────────────────────────────────────────────

  onSelectedPathFilterMappingChanged(path: string): void {
    this.selectedPathFilterFilterMapping = path;
  }

  onOverwriteFilterMapping(): void {
    this.filterModel.filterMapping = this.selectedPathFilterFilterMapping;
    this.updateFilterExpressionResult(this.selectedPathFilterFilterMapping);
  }

  /** Inserts the selected template path at the cursor of the filter expression, replacing a selection. */
  onInsertFilterPath(): void {
    const editor = this.filterEditor;
    const path = this.selectedPathFilterFilterMapping;
    if (!editor || !path) return;
    const range = editor.getSelection();
    if (!range) return;
    editor.executeEdits('insert-path', [{ range, text: path, forceMoveMarkers: true }]);
    editor.focus();
  }

  async updateFilterExpressionResult(path: string, templateOverride?: Template): Promise<void> {
    this.clearAlerts();
    const epoch = this.filterEpoch;
    try {
      // Use an explicitly supplied template first (passed by the parent when it
      // has already expanded the templates but Angular hasn't yet propagated the
      // @Input change to this child). Fall back to the live editor content, then
      // to the @Input sourceTemplate as a last resort.
      const template = templateOverride ?? this.getSourceTemplate() ?? this.sourceTemplate();
      const result = await this.stepperService.evaluateFilterExpression(
        template,
        path
      );
      // The host adopted another filter while this evaluated: its result would restore the old expression
      if (epoch !== this.filterEpoch) return;
      this.filterModel.filterExpression = result;
      this.filterModel.filterMapping = path;
      this.filterMappingChange.emit(path);
      // Patch the FormControl so the input field shows the value.
      // emitEvent: false prevents triggering the valueChanges subscription again.
      this.filterFormly().get('filterMapping')?.setValue(path, { emitEvent: false });
      if (result.valid) {
        // Clear any error left by an earlier failed evaluation: setValue({emitEvent: false})
        // does not re-run validation, so without this the control stays invalid forever once
        // a single evaluation has failed (e.g. the first one, fired before the source template
        // was expanded), even though the current expression evaluates fine.
        this.filterFormly().get('filterMapping')?.setErrors(null);
      } else {
        // A non-boolean result still populates filterModel.filterExpression above, so the
        // Filter Result box shows what the expression actually evaluated to alongside the error.
        this.filterFormly().get('filterMapping')?.setErrors({ validationError: { message: result.message } });
        this.filterFormly().get('filterMapping')?.markAsTouched();
      }
    } catch (error) {
      if (epoch !== this.filterEpoch) return;
      this.filterModel.filterExpression ??= { result: '', resultType: '', valid: false };
      this.filterModel.filterExpression.valid = false;
      this.filterFormly().get('filterMapping')?.setErrors({ validationError: { message: error.message } });
      this.filterFormly().get('filterMapping')?.markAsTouched();
    }
    this.filterModel = { ...this.filterModel };
    // OnPush: this runs after an await, from the debounced filter input, from the input effects, and when
    // the host calls it directly, so no event of this view marks it for checking.
    // The user may have left the tab while the evaluation ran; a destroyed step has no view left to refresh.
    if (this.destroyed) return;
    this.cdr.markForCheck();
  }

  // ─── Template content changes ───────────────────────────────────────────────

  onSourceTemplateChanged(contentChanges: ContentChanges): void {
    // Only validates; the host reads the content via getSourceTemplate() when it needs it
    // (leaving the step, saving), so nothing is emitted per keystroke.
    this.sourceIssues = this.validateTemplateChange(contentChanges, this.sourceTemplate(), this.showSourceMetadata);
  }

  onTargetTemplateChanged(contentChanges: ContentChanges): void {
    // Like onSourceTemplateChanged, don't emit upward. This used to emit targetTemplateChange on
    // every keystroke so the parent's targetTemplate stayed "live" — but that reassignment flows
    // straight back down through the parent's [data]="targetTemplate" binding into
    // JsonEditorComponent's data setter, which calls editor.set() and resets the editor's
    // content/cursor, visibly interrupting typing. The host reads getTargetTemplate() instead.
    this.validateTemplateChange(contentChanges, this.targetTemplate(), this.showTargetMetadata);
  }

  /** Validates an edit, records the verdict in contentChangeValid and returns what is wrong with it. */
  private validateTemplateChange(
    contentChanges: ContentChanges,
    baseline: Template | undefined,
    showMetadata: boolean
  ): TemplateIssues {
    const { previousContent, updatedContent } = contentChanges;
    let updatedJson: Template | undefined;

    if ('text' in updatedContent && updatedContent['text']) {
      try { updatedJson = JSON.parse(updatedContent['text']); }
      catch {
        // Mid-edit text that does not parse yet: nothing to judge.
        this.contentChangeValid = true;
        return NO_TEMPLATE_ISSUES;
      }
    } else {
      updatedJson = updatedContent['json'];
    }

    // Metadata keys (_IDENTITY_, _TOPIC_LEVEL_, _CONTEXT_DATA_) are hidden from the editor
    // when showMetadata is false, so they are absent from updatedJson. Restore them from the
    // original (full) template so they are never dropped on save.
    if (!showMetadata) {
      updatedJson = this.restoreMetadataKeys(updatedJson, baseline);
    }

    if (previousContent) {
      if ('text' in previousContent && previousContent['text']) {
        try { baseline = JSON.parse(previousContent['text']); } catch { /* keep fallback */ }
      } else if ('json' in previousContent) {
        // The editor reports parsed JSON here; the library types it as unknown.
        baseline = previousContent['json'] as Template;
      }
    }

    // Metadata keys can't be edited via the UI while hidden, so there is nothing to protect
    // against — skip the check to avoid false positives from their absence in the editor content.
    const hasProtectedChanges = showMetadata
      && this.stepperConfiguration().allowTemplateExpansion
      && !validateProtectedFields(baseline, updatedJson);
    const isTransformationTypeValid = checkTransformationType(this.mapping().transformationType, updatedJson);
    const isValid = !hasProtectedChanges && isTransformationTypeValid;
    this.contentChangeValid = isValid;

    if (hasProtectedChanges && this.stepperConfiguration().allowTemplateExpansion) {
      this.raiseAlert({ type: 'warning', text: gettext('Warning: Changes to _IDENTITY_, _TOPIC_LEVEL_, or _CONTEXT_DATA_ will be reverted when saving.') });
    }
    return { protectedFieldsChanged: hasProtectedChanges, arrayNeedsSmartFunction: !isTransformationTypeValid };
  }

  // ─── Sample target templates ────────────────────────────────────────────────

  onSampleTargetTemplatesButton(): void {
    const newTarget = this.stepperService.computeSampleTargetTemplate(this.mapping(), this.stepperConfiguration());
    this.editorTargetStepTemplate()?.set(this.computeDisplayedTemplate(newTarget, this.showTargetMetadata));
    this.targetTemplateChange.emit(newTarget);
  }

  // ─── Helpers ───────────────────────────────────────────────────────────────

  raiseAlert(alert: Alert): void {
    this.clearAlerts();
    this.alertService.add(alert);
  }

  clearAlerts(): void {
    this.alertService.state.forEach(a => {
      if (a.type === 'info' || a.type === 'warning') this.alertService.remove(a);
    });
  }
}
