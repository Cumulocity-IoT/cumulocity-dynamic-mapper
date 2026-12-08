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

import { TranslateService } from '@ngx-translate/core';
import { ChangeDetectorRef, Component, inject, Input, OnDestroy, OnInit, ViewEncapsulation, ChangeDetectionStrategy, signal } from '@angular/core';
import { AbstractControl, FormBuilder, FormGroup, ValidationErrors, Validators } from '@angular/forms';
import { BottomDrawerRef, BottomDrawerService, CoreModule, ModalLabels } from '@c8y/ngx-components';
import { BehaviorSubject, Observable, Subject, map, shareReplay, takeUntil } from 'rxjs';
import * as jsYaml from 'js-yaml';
import {
  Direction,
  Extension,
  ExtensionEntry,
  ExtensionType,
  MappingType,
  MappingTypeDescriptionMap,
  MappingTypeLabels,
  SharedService,
  TransformationType,
  TransformationTypeDescriptions,
  TransformationTypeLabels
} from '../../shared';
import { CodeEditorDrawerComponent } from '../../shared/component/code-explorer/code-editor-drawer.component';
import { CodeTemplate, ServiceConfiguration } from '../../configuration';
import { base64ToString, stringToBase64, stripTemplateMetadataTags } from '../../shared/mapping/util';
import { ExtensionService } from '../../extension';
import { AiAgentService, resolveRequiredAgentName } from '../core/ai-agent.service';

// Types
interface SelectOption<T> {
  label: string;
  value: T;
  description?: string;
  id?: string;
}

type MappingTypeOption = SelectOption<MappingType>;
type TransformationTypeOption = SelectOption<TransformationType>;
type CodeTemplateOption = SelectOption<CodeTemplate>;

interface SaveResult {
  mappingType: MappingType;
  transformationType: TransformationType;
  codeTemplate?: CodeTemplate;
  extension?: Partial<ExtensionEntry>;
  /** User chose to generate the mapping content via AI (Smart Function code or JSONata
   *  substitutions) instead of defining it manually. The actual generation happens later,
   *  once the transformation step has real source/target templates. */
  generateSmartFunctionWithAI?: boolean;
}

/** A c8y-select value: a plain string or a `{ value, label }` object. */
type SelectValue = string | { value?: string; label?: string } | null | undefined;

@Component({
  selector: 'd11r-mapping-type-drawer',
  host: { class: 'flex-grow d-col fit-h' },
  templateUrl: './mapping-type-drawer.component.html',
  // Keeps the form readable on wide screens: full-width dropdowns are hard to scan and leave the
  // rest of the card empty.
  styles: ['.d11r-mapping-type-form { max-width: 760px; margin-inline: auto; }'],
  encapsulation: ViewEncapsulation.None,
  changeDetection: ChangeDetectionStrategy.OnPush,
  standalone: true,
  imports: [CoreModule]
})
export class MappingTypeDrawerComponent implements OnInit, OnDestroy {
  @Input() direction: Direction;
  /** Mapping type to preselect instead of the default (e.g. ANY_PAYLOAD for a binary message).
   *  Ignored when that type is not available for the direction. */
  @Input() preferredMappingType?: MappingType;

  // Services
  private readonly cdr = inject(ChangeDetectorRef);
  private readonly translateService = inject(TranslateService);
  private readonly bottomDrawerRef = inject(BottomDrawerRef);
  private readonly sharedService = inject(SharedService);
  private readonly extensionService = inject(ExtensionService);
  private readonly aiAgentService = inject(AiAgentService);
  private readonly fb = inject(FormBuilder);
  private readonly bottomDrawerService = inject(BottomDrawerService);
  private readonly destroy$ = new Subject<void>();

  // Constants - Remove 'as const' to allow normal type checking
  private readonly DEFAULTS = {
    MAPPING_TYPE: MappingType.JSON,
    TRANSFORMATION_TYPE: TransformationType.SMART_FUNCTION
  };

  private readonly EXPERT_MODE_EXCLUDED_TYPES: MappingType[] = [
    // eslint-disable-next-line @typescript-eslint/no-deprecated -- legacy type still shown for not-yet-migrated mappings
    MappingType.EXTENSION_JAVA,
  ];

  private readonly CODE_TEMPLATE_TYPES: TransformationType[] = [
    TransformationType.SMART_FUNCTION
  ];

  /** Transformation types for which an AI agent can generate the mapping content.
   *  Mirrors the branches in `MappingStepperService.checkAIAgentDeployment`. */
  private readonly AI_GENERATION_TYPES: TransformationType[] = [
    TransformationType.SMART_FUNCTION,
    TransformationType.JSONATA
  ];

  // Public properties
  readonly labels: ModalLabels = { ok: 'Select', cancel: 'Cancel' };
  
  private readonly formGroupState = signal<FormGroup>(undefined as unknown as FormGroup);
  get formGroup(): FormGroup { return this.formGroupState(); }
  set formGroup(value: FormGroup) { this.formGroupState.set(value); }
  private readonly mappingTypeOptionsState = signal<MappingTypeOption[]>([]);
  get mappingTypeOptions(): MappingTypeOption[] { return this.mappingTypeOptionsState(); }
  set mappingTypeOptions(value: MappingTypeOption[]) { this.mappingTypeOptionsState.set(value); }
  private readonly transformationTypeOptionsState = signal<TransformationTypeOption[]>([]);
  get transformationTypeOptions(): TransformationTypeOption[] { return this.transformationTypeOptionsState(); }
  set transformationTypeOptions(value: TransformationTypeOption[]) { this.transformationTypeOptionsState.set(value); }
  private readonly codeTemplateOptionsState = signal<CodeTemplateOption[]>([]);
  get codeTemplateOptions(): CodeTemplateOption[] { return this.codeTemplateOptionsState(); }
  set codeTemplateOptions(value: CodeTemplateOption[]) { this.codeTemplateOptionsState.set(value); }
  private readonly extensionItemsState = signal<string[]>([]);
  get extensionItems(): string[] { return this.extensionItemsState(); }
  set extensionItems(value: string[]) { this.extensionItemsState.set(value); }
  extensionEventItems$: Observable<{ label: string; value: string }[]>;
  private readonly hasExtensionParameterState = signal<boolean>(false);
  get hasExtensionParameter(): boolean { return this.hasExtensionParameterState(); }
  set hasExtensionParameter(value: boolean) { this.hasExtensionParameterState.set(value); }

  private readonly extensionEvents$ = new BehaviorSubject<ExtensionEntry[]>([]);
  private extensions = new Map<string, Extension>();
  
  private readonly isLoadingState = signal<boolean>(true);
  get isLoading(): boolean { return this.isLoadingState(); }
  set isLoading(value: boolean) { this.isLoadingState.set(value); }
  private readonly isLoadingCodeTemplatesState = signal<boolean>(false);
  get isLoadingCodeTemplates(): boolean { return this.isLoadingCodeTemplatesState(); }
  set isLoadingCodeTemplates(value: boolean) { this.isLoadingCodeTemplatesState.set(value); }
  private readonly isLoadingExtensionsState = signal<boolean>(false);
  get isLoadingExtensions(): boolean { return this.isLoadingExtensionsState(); }
  set isLoadingExtensions(value: boolean) { this.isLoadingExtensionsState.set(value); }
  showTransformationType = false;
  /** True if the deployed-agents check itself failed (network/parse error) rather than the
   *  service genuinely reporting no agents — shown to the user so they don't mistake a
   *  transient failure for "AI is not configured for this transformation type". */
  aiAvailabilityCheckFailed = false;
  aiCapabilitiesDisabled = false;
  private serviceConfiguration: ServiceConfiguration;
  private deployedAgentNames = new Set<string>();

  // Promise for modal result
  private _resolve: (value: SaveResult) => void;
  private _reject: (reason?: unknown) => void;
  
  result = new Promise<SaveResult>((resolve, reject) => {
    this._resolve = resolve;
    this._reject = reject;
  });

  async ngOnInit(): Promise<void> {
    this.extensionEventItems$ = this.extensionEvents$.pipe(
      map((events: ExtensionEntry[]) =>
        (events || []).map(e => ({
          label: e.description ? `${e.eventName} — ${e.description}` : e.eventName,
          value: e.eventName,
          description: e.description
        }))
      ),
      shareReplay(1)
    );
    try {
      this.serviceConfiguration = await this.sharedService.getServiceConfiguration();
      await this.checkAIAgentAvailability();
      await this.initializeForm();
      this.setupFormSubscriptions();
    } finally {
      this.isLoading = false;
      this.cdr.markForCheck();
    }
  }

  ngOnDestroy(): void {
    this.destroy$.next();
    this.destroy$.complete();
  }

  // Public methods
  onCancel(): void {
    this._reject('User canceled');
    this.bottomDrawerRef.close();
  }

  onContinue(): void {
    if (this.shouldShowTransformationType()) {
      this.formGroup.get('transformationType')?.markAsTouched();
    }
    if (!this.formGroup.valid) return;

    const { mappingType, transformationType, codeTemplate, codeTemplateSource, extensionName, eventName, extensionParameter } = this.formGroup.getRawValue();
    const resolvedType: TransformationType = transformationType?.value || TransformationType.SMART_FUNCTION;
    const generateWithAI = this.isAIGenerationSelected(codeTemplateSource);

    let extension: Partial<ExtensionEntry> | undefined;
    if (this.shouldShowExtensionSelectors() && extensionName) {
      const extName = this.resolveSelectString(extensionName);
      if (extName) {
        extension = { extensionName: extName };
        const evtName = this.resolveSelectString(eventName);
        if (evtName) {
          extension.eventName = evtName;
          // Enrich with full entry details
          const ext = this.extensions.get(extName);
          if (ext?.extensionEntries) {
            const entry = Object.values(ext.extensionEntries as Record<string, ExtensionEntry>)
              .find(e => e.eventName === evtName);
            if (entry) {
              Object.assign(extension, {
                extensionType: entry.extensionType,
                direction: entry.direction,
                fqnClassName: entry.fqnClassName,
                loaded: entry.loaded,
                message: entry.message,
                parameter: entry.parameter ? this.yamlToConfiguration(extensionParameter) : undefined
              });
            }
          }
        }
      }
    }

    this._resolve({
      mappingType: mappingType.value,
      transformationType: resolvedType,
      codeTemplate: !generateWithAI && codeTemplate?.value
        ? this.applyESMToTemplate(codeTemplate.value, resolvedType)
        : undefined,
      extension,
      generateSmartFunctionWithAI: generateWithAI
    });
    this.bottomDrawerRef.close();
  }

  /** Gates the "Choose manually / Choose Code Template vs. Generate with AI" choice, for any
   *  transformation type that has a deployed AI agent (mirroring `MappingStepperService.checkAIAgentDeployment`).
   *  Shown in both standard and Expert Mode — the transformation type (and thus AI agent) is always
   *  resolved via the default even when the Transformation Type selector itself is hidden. */
  shouldShowAIGenerationChoice(): boolean {
    const option = this.formGroup?.get('transformationType')?.value as TransformationTypeOption;
    if (!option?.value || !this.AI_GENERATION_TYPES.includes(option.value)) return false;
    return this.isAIAgentDeployedFor(option.value);
  }

  /** Gates the "could not verify AI availability" warning to transformation types AI would
   *  otherwise have been offered for — showing it for e.g. EXTENSION_JAVA (which never offers
   *  AI generation) would be noise, since manual entry is the only option there regardless. */
  shouldShowAIAvailabilityWarning(): boolean {
    if (!this.aiAvailabilityCheckFailed) return false;
    const option = this.formGroup?.get('transformationType')?.value as TransformationTypeOption;
    return !!option?.value && this.AI_GENERATION_TYPES.includes(option.value);
  }

  shouldShowAIDisabledInfo(): boolean {
    if (!this.aiCapabilitiesDisabled) return false;
    const option = this.formGroup?.get('transformationType')?.value as TransformationTypeOption;
    return !!option?.value && this.AI_GENERATION_TYPES.includes(option.value);
  }

  /** AI would be offered for this transformation type, but no usable agent was found. Distinct from
   *  the kill switch and from a failed availability check, which have their own hints. */
  shouldShowAINotDeployedInfo(): boolean {
    if (this.aiCapabilitiesDisabled || this.aiAvailabilityCheckFailed) return false;
    const option = this.formGroup?.get('transformationType')?.value as TransformationTypeOption;
    return !!option?.value && this.AI_GENERATION_TYPES.includes(option.value)
      && !this.isAIAgentDeployedFor(option.value);
  }

  getAINotDeployedText(): string {
    const option = this.formGroup?.get('transformationType')?.value as TransformationTypeOption;
    const agentName = resolveRequiredAgentName(option?.value, this.serviceConfiguration);
    const typeLabel = option?.value === TransformationType.SMART_FUNCTION ? 'Smart Function' : 'JSONata';
    if (!agentName) {
      return `AI generation is unavailable: no ${typeLabel} agent is configured in the service configuration.`;
    }
    if (this.aiAgentService.agentListError) {
      return `AI generation is unavailable: the list of AI agents could not be loaded (${this.aiAgentService.agentListError}).`;
    }
    return `AI generation is unavailable: agent "${agentName}" is not deployed in this tenant.`;
  }

  /** Whether the code-template dropdown should be shown — hidden once the user picks "Generate with AI".
   *  Only relevant for Smart Function; JSONata has no code-template concept. */
  shouldShowCodeTemplateDropdown(): boolean {
    if (!this.shouldShowCodeTemplate()) return false;
    return !this.isAIGenerationSelected();
  }

  /** Label for the "manual" radio option — differs since only Smart Function has code templates. */
  getManualChoiceLabel(): string {
    const option = this.formGroup?.get('transformationType')?.value as TransformationTypeOption;
    return option?.value === TransformationType.SMART_FUNCTION ? 'Choose Code Template' : 'Define Manually';
  }

  getAIGenerationChoiceHeading(): string {
    const option = this.formGroup?.get('transformationType')?.value as TransformationTypeOption;
    return option?.value === TransformationType.SMART_FUNCTION ? 'Smart Function Source' : 'Substitutions Source';
  }

  getAIGenerationExplanationText(): string {
    const option = this.formGroup?.get('transformationType')?.value as TransformationTypeOption;
    return option?.value === TransformationType.SMART_FUNCTION
      ? 'A Smart Function will be generated by the AI agent once you reach the Transformation step, based on the source and target templates defined there.'
      : 'Substitutions will be generated by the AI agent once you reach the Transformation step, based on the source and target templates defined there.';
  }

  /**
   * True once the user has picked "Generate with AI" in the choice control. The actual AI call
   * happens later, once the transformation step has real source/target templates to work with
   * (this drawer only has empty placeholders).
   */
  isAIGenerationSelected(rawValue?: string): boolean {
    const option = this.formGroup?.get('transformationType')?.value as TransformationTypeOption;
    if (!option?.value || !this.isAIAgentDeployedFor(option.value)) return false;
    const value = rawValue ?? this.formGroup?.get('codeTemplateSource')?.value;
    return value === 'ai';
  }

  /** Whether an AI agent is deployed that can generate content for the given transformation type. */
  private isAIAgentDeployedFor(transformationType: TransformationType | undefined): boolean {
    if (!this.AI_GENERATION_TYPES.includes(transformationType)) return false;
    const agentName = resolveRequiredAgentName(transformationType, this.serviceConfiguration);
    return !!agentName && this.deployedAgentNames.has(agentName);
  }

  private async checkAIAgentAvailability(): Promise<void> {
    try {
      const settings = await this.aiAgentService.getAISettings(true);
      this.aiCapabilitiesDisabled = settings.killSwitch;
      if (settings.killSwitch) {
        this.deployedAgentNames = new Set();
        this.aiAvailabilityCheckFailed = false;
        return;
      }
      const agents = await this.aiAgentService.getAIAgents(true);
      this.deployedAgentNames = new Set(agents.map(agent => agent.name));
      this.aiAvailabilityCheckFailed = false;
    } catch (error) {
      console.error('Failed to check AI agent availability:', error);
      this.aiCapabilitiesDisabled = false;
      this.deployedAgentNames = new Set();
      this.aiAvailabilityCheckFailed = true;
    }
  }

  viewCode(): void {
    const codeTemplateOption = this.formGroup.get('codeTemplate')?.value as CodeTemplateOption;
    const transformationTypeOption = this.formGroup.get('transformationType')?.value as TransformationTypeOption;
    if (!codeTemplateOption?.value) return;

    const displayTemplate = transformationTypeOption?.value
      ? this.applyESMToTemplate(codeTemplateOption.value, transformationTypeOption.value)
      : codeTemplateOption.value;

    this.bottomDrawerService.openDrawer(CodeEditorDrawerComponent, {
      initialState: {
        encodedCode: displayTemplate.code,
        sourceSystem: 'Template',
        action: 'view'
      }
    });
  }

  /**
   * When supportESM is enabled, appends the appropriate `export { … }` statement
   * to the template code so the mapping runs as an ES module in GraalJS.
   * The code field is base64-encoded; this method decodes, patches, and re-encodes it.
   * Returns the original template unchanged if ESM is off or the export is already present.
   */
  private applyESMToTemplate(template: CodeTemplate, transformationType: TransformationType): CodeTemplate {
    if (!this.serviceConfiguration?.supportESM) return template;

    const exportName =
      transformationType === TransformationType.SMART_FUNCTION ? 'onMessage' :
      null;

    if (!exportName) return template;

    const decoded = stripTemplateMetadataTags(base64ToString(template.code));
    const exportStatement = `export { ${exportName} };`;
    // Match any spacing variant: "export {onMessage}" or "export { onMessage }"
    const exportPattern = new RegExp(`export\\s*\\{\\s*${exportName}\\s*\\}`);
    if (exportPattern.test(decoded)) return template;

    const patched =
      decoded.trimEnd() +
      '\n\n// ── ESM export (added automatically because Support ESM is enabled) ──────────\n' +
      exportStatement + '\n';

    return { ...template, code: stringToBase64(patched) };
  }

  // Template helpers
  getMappingTypeDescription(): string {
    const option = this.formGroup?.get('mappingType')?.value as MappingTypeOption;
    const description = option?.value ? MappingTypeDescriptionMap[option.value]?.description : '';
    return description ? this.translateService.instant(description) : '';
  }

  getTransformationTypeDescription(): string {
    const option = this.formGroup?.get('transformationType')?.value as TransformationTypeOption;
    return option?.value ? TransformationTypeDescriptions[option.value] : '';
  }

  getCodeTemplateDescription(): string {
    const option = this.formGroup?.get('codeTemplate')?.value as CodeTemplateOption;
    return option?.description || 'Select a code template to use as a starting point for your transformation';
  }

  shouldShowTransformationType(): boolean {
    if (!this.showTransformationType) return false;

    const option = this.formGroup?.get('mappingType')?.value as MappingTypeOption;
    if (!option?.value) return false;

    const supported = this.getSupportedTransformationTypes(option.value);
    // A single supported type (e.g. SPARKPLUGB → SMART_FUNCTION) is auto-selected by
    // updateTransformationTypeOptions() and has nothing for the user to choose — hide the
    // selector rather than showing a forced, un-actionable dropdown.
    return supported.length > 1;
  }

  shouldShowCodeTemplate(): boolean {
    const option = this.formGroup?.get('transformationType')?.value as TransformationTypeOption;
    return option?.value ? this.CODE_TEMPLATE_TYPES.includes(option.value) : false;
  }

  shouldShowExtensionSelectors(): boolean {
    const option = this.formGroup?.get('transformationType')?.value as TransformationTypeOption;
    return option?.value === TransformationType.EXTENSION_JAVA;
  }

  getExtensionEventLabel(): string {
    return this.formGroup?.get('extensionName')?.value || '';
  }

  // Private initialization methods
  private async initializeForm(): Promise<void> {
    const defaultMappingType = this.getDefaultMappingType();
    const defaultTransformationType = this.getDefaultTransformationType(this.getSupportedTransformationTypes(defaultMappingType));

    const initialMappingType = this.createMappingTypeOption(defaultMappingType);
    const initialTransformationType = this.createTransformationTypeOption(defaultTransformationType);
    
    await this.loadCodeTemplates(defaultTransformationType);

    const defaultCodeTemplateSource = this.isAIAgentDeployedFor(defaultTransformationType) ? 'ai' : 'template';
    this.formGroup = this.fb.group({
      expertMode: [false],
      mappingType: [initialMappingType],
      transformationType: [initialTransformationType],
      codeTemplateSource: [defaultCodeTemplateSource],
      codeTemplate: [defaultCodeTemplateSource === 'ai' ? null : this.defaultCodeTemplateOption()],
      extensionName: [null],
      eventName: [null],
      extensionParameter: [null]
    });

    this.updateMappingTypeOptions();
    this.updateTransformationTypeOptions();
  }

  private setupFormSubscriptions(): void {
    this.formGroup.get('expertMode')?.valueChanges
      .pipe(takeUntil(this.destroy$))
      .subscribe(enabled => this.onExpertModeChange(enabled));

    this.formGroup.get('mappingType')?.valueChanges
      .pipe(takeUntil(this.destroy$))
      .subscribe(option => this.onMappingTypeChange(option));

    this.formGroup.get('transformationType')?.valueChanges
      .pipe(takeUntil(this.destroy$))
      .subscribe(option => this.onTransformationTypeChange(option));

    this.formGroup.get('codeTemplateSource')?.valueChanges
      .pipe(takeUntil(this.destroy$))
      .subscribe(source => {
        // Switching to "Generate with AI" clears any picked template; switching back re-selects
        // the first available template, mirroring the initial default.
        if (source === 'ai') {
          this.formGroup.patchValue({ codeTemplate: null }, { emitEvent: false });
        } else if (!this.formGroup.get('codeTemplate')?.value && this.codeTemplateOptions.length > 0) {
          this.formGroup.patchValue({ codeTemplate: this.defaultCodeTemplateOption() }, { emitEvent: false });
        }
      });

    this.formGroup.get('extensionName')?.valueChanges
      .pipe(takeUntil(this.destroy$))
      .subscribe(name => this.onExtensionNameChange(name));

    this.formGroup.get('eventName')?.valueChanges
      .pipe(takeUntil(this.destroy$))
      .subscribe(event => this.onExtensionEventChange(event));
  }

  // Event handlers
  private onExpertModeChange(expertMode: boolean): void {
    this.showTransformationType = expertMode;
    const transformationControl = this.formGroup.get('transformationType');

    if (expertMode) {
      transformationControl?.enable();
      // Clear value so user must explicitly select a transformation type
      transformationControl?.setValue(null, { emitEvent: false });
    } else {
      transformationControl?.disable();
      this.resetToDefaultsIfNeeded();
    }

    this.updateMappingTypeOptions();
    this.updateTransformationTypeOptions();
    this.updateTransformationTypeValidators();
  }

  private onMappingTypeChange(_option: MappingTypeOption): void {
    this.updateTransformationTypeOptions();
    this.updateTransformationTypeValidators();
  }

  private async onTransformationTypeChange(option: TransformationTypeOption): Promise<void> {
    if (!option?.value) return;

    const defaultCodeTemplateSource = this.isAIAgentDeployedFor(option.value) ? 'ai' : 'template';
    this.isLoadingCodeTemplates = true;
    this.formGroup.patchValue({ codeTemplateSource: defaultCodeTemplateSource, codeTemplate: null, extensionName: null, eventName: null }, { emitEvent: false });
    this.codeTemplateOptions = [];
    this.extensionItems = [];
    this.extensionEvents$.next([]);
    this.hasExtensionParameter = false;

    await this.loadCodeTemplates(option.value);

    if (defaultCodeTemplateSource === 'template' && this.codeTemplateOptions.length > 0) {
      this.formGroup.patchValue({ codeTemplate: this.defaultCodeTemplateOption() }, { emitEvent: false });
    }

    if (option.value === TransformationType.EXTENSION_JAVA) {
      await this.loadExtensions();
    }

    this.updateExtensionValidators();
    this.isLoadingCodeTemplates = false;
  }

  private async loadExtensions(): Promise<void> {
    this.isLoadingExtensions = true;
    try {
      this.extensions = await this.extensionService.getProcessorExtensions() as Map<string, Extension>;
      this.extensionItems = Array.from(this.extensions.keys());
    } catch (error) {
      console.error('Failed to load extensions:', error);
      this.extensions = new Map();
      this.extensionItems = [];
    } finally {
      this.isLoadingExtensions = false;
    }
  }

  /** Mirrors updateTransformationTypeValidators(): extensionName/eventName are required only while
   *  the extension selectors are actually shown (transformationType === EXTENSION_JAVA). */
  private updateExtensionValidators(): void {
    const extensionNameControl = this.formGroup.get('extensionName');
    const eventNameControl = this.formGroup.get('eventName');
    if (!extensionNameControl || !eventNameControl) return;

    if (this.shouldShowExtensionSelectors()) {
      extensionNameControl.setValidators([Validators.required]);
      eventNameControl.setValidators([Validators.required]);
    } else {
      extensionNameControl.clearValidators();
      eventNameControl.clearValidators();
    }
    extensionNameControl.updateValueAndValidity({ emitEvent: false });
    eventNameControl.updateValueAndValidity({ emitEvent: false });
  }

  private onExtensionNameChange(selected: SelectValue): void {
    const extensionName = this.resolveSelectString(selected);
    if (!extensionName) {
      this.extensionEvents$.next([]);
      this.formGroup.patchValue({ eventName: null }, { emitEvent: false });
      this.hasExtensionParameter = false;
      return;
    }
    const extension = this.extensions.get(extensionName);
    if (!extension?.extensionEntries) {
      this.extensionEvents$.next([]);
      return;
    }
    const allEntries = Object.values(extension.extensionEntries as Record<string, ExtensionEntry>);
    const targetType = this.direction === Direction.INBOUND
      ? ExtensionType.EXTENSION_INBOUND
      : ExtensionType.EXTENSION_OUTBOUND;
    const filtered = allEntries.filter(e => e.extensionType === targetType);
    this.extensionEvents$.next(filtered);
    this.formGroup.patchValue({ eventName: null }, { emitEvent: false });
    this.hasExtensionParameter = false;
  }

  private onExtensionEventChange(selected: SelectValue): void {
    const eventName = this.resolveSelectString(selected);
    const rawExtName = this.formGroup.get('extensionName')?.value;
    const extensionName = this.resolveSelectString(rawExtName);
    if (!extensionName || !eventName) {
      this.hasExtensionParameter = false;
      return;
    }
    const extension = this.extensions.get(extensionName);
    if (!extension?.extensionEntries) return;
    const entry = Object.values(extension.extensionEntries as Record<string, ExtensionEntry>)
      .find(e => e.eventName === eventName);
    this.hasExtensionParameter = !!entry?.parameter;
    this.formGroup.patchValue(
      { extensionParameter: this.configurationToYaml(entry?.parameter) },
      { emitEvent: false }
    );
  }

  private configurationToYaml(configuration: Record<string, unknown> | undefined): string {
    if (!configuration) return '';
    try {
      return jsYaml.dump(configuration, { indent: 2 });
    } catch {
      return '';
    }
  }

  private yamlToConfiguration(yaml: string): Record<string, unknown> | undefined {
    if (!yaml?.trim()) return undefined;
    try {
      const parsed = jsYaml.load(yaml);
      return (parsed && typeof parsed === 'object') ? parsed as Record<string, unknown> : undefined;
    } catch {
      return undefined;
    }
  }

  /** Normalize a c8y-select value (may be a plain string or a {value, label} object) to a string. */
  private resolveSelectString(raw: SelectValue): string | null {
    if (!raw) return null;
    return typeof raw === 'string' ? raw : (raw?.value ?? null);
  }

  getExtensionNameString(): string {
    return this.resolveSelectString(this.formGroup?.get('extensionName')?.value) || '';
  }

  // Helper methods
  private getDefaultMappingType(): MappingType {
    const enabledTypes = Object.values(MappingType).filter(type => {
      const config = MappingTypeDescriptionMap[type];
      return config?.enabled && this.isDirectionSupported(type);
    });

    if (this.preferredMappingType && enabledTypes.includes(this.preferredMappingType)) {
      return this.preferredMappingType;
    }

    return enabledTypes.includes(this.DEFAULTS.MAPPING_TYPE) 
      ? this.DEFAULTS.MAPPING_TYPE 
      : enabledTypes[0] || this.DEFAULTS.MAPPING_TYPE;
  }

  private getDefaultTransformationType(supportedTypes: TransformationType[]): TransformationType {
    return supportedTypes.includes(this.DEFAULTS.TRANSFORMATION_TYPE)
      ? this.DEFAULTS.TRANSFORMATION_TYPE
      : supportedTypes[0] || this.DEFAULTS.TRANSFORMATION_TYPE;
  }

  private resetToDefaultsIfNeeded(): void {
    const currentMapping = this.formGroup.get('mappingType')?.value as MappingTypeOption;
    
    if (currentMapping?.value && this.EXPERT_MODE_EXCLUDED_TYPES.includes(currentMapping.value)) {
      const defaultMapping = this.createMappingTypeOption(this.getDefaultMappingType());
      this.formGroup.patchValue({ mappingType: defaultMapping });
    }

    const mappingType = currentMapping?.value || this.DEFAULTS.MAPPING_TYPE;
    const defaultTransformation = this.getDefaultTransformationType(this.getSupportedTransformationTypes(mappingType));
    
    this.formGroup.patchValue({
      transformationType: this.createTransformationTypeOption(defaultTransformation)
    });
  }

  private updateMappingTypeOptions(): void {
    this.mappingTypeOptions = Object.values(MappingType)
      .filter(type => this.shouldIncludeMappingType(type))
      .map(type => this.createMappingTypeOption(type));
  }

  private updateTransformationTypeOptions(): void {
    const currentMapping = this.formGroup?.get('mappingType')?.value as MappingTypeOption;
    if (!currentMapping?.value) {
      this.transformationTypeOptions = [];
      return;
    }

    this.transformationTypeOptions = this.getSupportedTransformationTypes(currentMapping.value).map(type =>
      this.createTransformationTypeOption(type)
    );

    // Preserve current selection only if it is still valid in the new options list.
    // Never auto-select: user must explicitly pick when the selection is cleared.
    const currentTransformation = this.formGroup?.get('transformationType')?.value as TransformationTypeOption;
    const matchingOption = this.transformationTypeOptions.find(o => o.value === currentTransformation?.value);

    if (matchingOption) {
      // Still valid — update reference so c8y-select can match it
      this.formGroup.patchValue({ transformationType: matchingOption }, { emitEvent: false });
    } else if (this.transformationTypeOptions.length === 1) {
      // Only one option available (e.g. ANY_PAYLOAD → SMART_FUNCTION) — auto-select it.
      // Use emitEvent: false to avoid a second pass through the subscription, then manually
      // trigger code-template loading if the type actually changed (the valueChanges event
      // would have done this, but it is suppressed here).
      const newOption = this.transformationTypeOptions[0];
      const prevValue = (this.formGroup?.get('transformationType')?.value as TransformationTypeOption)?.value;
      this.formGroup.patchValue({ transformationType: newOption }, { emitEvent: false });
      if (prevValue !== newOption.value) {
        this.onTransformationTypeChange(newOption);
      }
    } else {
      // No longer valid (or never set) — clear and require explicit selection
      this.formGroup.patchValue({ transformationType: null }, { emitEvent: false });
      this.codeTemplateOptions = [];
    }
    this.updateExtensionValidators();
  }

  private readonly transformationTypeValidator = (control: AbstractControl): ValidationErrors | null => {
    const option = control.value as TransformationTypeOption;
    if (!option?.value) {
      return { required: true };
    }
    const isInOptions = this.transformationTypeOptions.some(o => o.value === option.value);
    return isInOptions ? null : { invalidSelection: true };
  };

  private updateTransformationTypeValidators(): void {
    const transformationControl = this.formGroup.get('transformationType');
    if (!transformationControl) return;

    if (this.shouldShowTransformationType()) {
      transformationControl.setValidators([this.transformationTypeValidator]);
    } else {
      transformationControl.clearValidators();
    }
    transformationControl.updateValueAndValidity({ emitEvent: false });
  }

  /**
   * The template flagged as the default for the type, falling back to the first one. The list is
   * built from an unordered map on the server, so "the first" alone is arbitrary: it used to
   * preselect e.g. the stateful example instead of the plain default.
   */
  private defaultCodeTemplateOption(): CodeTemplateOption | null {
    return this.codeTemplateOptions.find(option => option.value?.defaultTemplate)
      ?? this.codeTemplateOptions[0]
      ?? null;
  }

  private async loadCodeTemplates(transformationType: TransformationType): Promise<void> {
    if (!this.CODE_TEMPLATE_TYPES.includes(transformationType)) {
      this.codeTemplateOptions = [];
      return;
    }

    try {
      const templates = await this.sharedService.getCodeTemplatesByType(this.direction, transformationType);
      
      this.codeTemplateOptions = templates.map(template => ({
        id: template.id,
        label: template.name || template.id,
        value: template,
        description: template.description || `Code template for ${transformationType}`
      }));
    } catch (error) {
      console.error('Failed to load code templates:', error);
      this.codeTemplateOptions = [];
    }
  }

  private shouldIncludeMappingType(type: MappingType): boolean {
    const mappingConfig = MappingTypeDescriptionMap[type];
    if (!mappingConfig?.enabled) return false;

    if (!this.isDirectionSupported(type)) return false;

    if (!this.showTransformationType && this.EXPERT_MODE_EXCLUDED_TYPES.includes(type)) {
      return false;
    }

    return true;
  }

  /** A mapping type is offered in a direction only if it has transformation types for it. */
  private isDirectionSupported(type: MappingType): boolean {
    return this.getSupportedTransformationTypes(type).length > 0;
  }

  private getSupportedTransformationTypes(type: MappingType): TransformationType[] {
    return MappingTypeDescriptionMap[type]?.transformationTypes?.[this.direction] ?? [];
  }

  // Factory methods for options
  private createMappingTypeOption(type: MappingType): MappingTypeOption {
    return {
      label: this.translateService.instant(MappingTypeLabels[type]),
      value: type,
      description: this.translateService.instant(MappingTypeDescriptionMap[type].description)
    };
  }

  private createTransformationTypeOption(type: TransformationType): TransformationTypeOption {
    return {
      label: TransformationTypeLabels[this.direction][type],
      value: type,
      description: TransformationTypeDescriptions[type]
    };
  }
}