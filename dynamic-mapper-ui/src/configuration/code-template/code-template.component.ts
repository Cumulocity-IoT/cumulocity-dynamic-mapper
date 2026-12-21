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
import { CommonModule } from '@angular/common';
import { HttpStatusCode } from '@angular/common/http';
import { AfterViewInit, Component, OnDestroy, OnInit, ViewChild, ViewEncapsulation, ChangeDetectionStrategy, signal, viewChild } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { ActivatedRoute, Router } from '@angular/router';
import { AlertService, BottomDrawerService, CoreModule } from '@c8y/ngx-components';
import { EditorComponent } from '@c8y/ngx-components/editor';
import { gettext } from '@c8y/ngx-components/gettext';
import { BsModalService } from 'ngx-bootstrap/modal';
import { PopoverModule } from 'ngx-bootstrap/popover';
import { BehaviorSubject } from 'rxjs';
import { base64ToString, stringToBase64 } from '../../shared/mapping/util';
import { ConfirmationModalComponent, Direction, Feature, ManageTemplateComponent, Operation, createCustomUuid } from '../../shared';
import { SharedService } from '../../shared/service/shared.service';
import { CodeTemplate, CodeTemplateMap, TemplateType, decodeCodeTemplates } from '../../shared/configuration/configuration.model';
import { createCompletionProviderFlowFunction } from '../../shared/mapping/stepper.model';
import { AiAgentService, resolveRequiredAgentName } from '../../mapping/core/ai-agent.service';
import { AgentObjectDefinition, AgentTextDefinition } from '../../shared/mapping/ai-prompt.model';
import { TransformationType } from '../../shared';
import { SharedCodeAiPromptComponent } from './shared-code-ai-prompt.component';

interface CodeTemplateEntry {
  key: string;
  name: string;
  description?: string;
  templateType: TemplateType;
  internal: boolean;
  readonly: boolean;
  defaultTemplate: boolean;
}

@Component({
  selector: 'd11r-shared-code',
  templateUrl: 'code-template.component.html',
  styleUrls: ['./code-template.component.style.css'],
  encapsulation: ViewEncapsulation.None,
  changeDetection: ChangeDetectionStrategy.OnPush,
  standalone: true,
  imports: [CoreModule, CommonModule, PopoverModule, EditorComponent, FormsModule]
})
export class CodeTemplateComponent implements OnInit, AfterViewInit, OnDestroy {
  readonly codeEditor = viewChild(EditorComponent);

  private readonly codeTemplateDecodedState = signal<CodeTemplate | undefined>(undefined);
  get codeTemplateDecoded(): CodeTemplate | undefined { return this.codeTemplateDecodedState(); }
  set codeTemplateDecoded(value: CodeTemplate | undefined) { this.codeTemplateDecodedState.set(value); }
  codeTemplatesDecoded: Map<string, CodeTemplate> = new Map<string, CodeTemplate>();
  codeTemplates!: CodeTemplateMap;
  private readonly templateState = signal<string>(undefined as unknown as string);
  get template(): string { return this.templateState(); }
  set template(value: string) { this.templateState.set(value); }
  defaultTemplate!: string;
  private readonly templateTypeState = signal<TemplateType>(undefined as unknown as TemplateType);
  get templateType(): TemplateType { return this.templateTypeState(); }
  set templateType(value: TemplateType) { this.templateTypeState.set(value); }
  TemplateType = TemplateType;
  codeTemplateEntries: CodeTemplateEntry[] = [];
  codeTemplateEntries$: BehaviorSubject<CodeTemplateEntry[]> = new BehaviorSubject<CodeTemplateEntry[]>([]);
  private readonly isLoadingState = signal<boolean>(false);
  get isLoading(): boolean { return this.isLoadingState(); }
  set isLoading(value: boolean) { this.isLoadingState.set(value); }

  private readonly editorOptionsState = signal<EditorComponent['editorOptions']>({
    minimap: { enabled: false },
    //  renderValidationDecorations: "on",
    language: 'javascript',
  });
  get editorOptions(): EditorComponent['editorOptions'] { return this.editorOptionsState(); }
  set editorOptions(value: EditorComponent['editorOptions']) { this.editorOptionsState.set(value); }
  feature!: Feature;
  private completionProviderDisposable?: { dispose(): void };
  /** Code of the selected template as last loaded/saved; Save is only enabled when the editor differs. */
  private readonly savedCodeState = signal<string>('');
  private get savedCode(): string { return this.savedCodeState(); }
  private set savedCode(value: string) { this.savedCodeState.set(value); }
  private readonly aiAgentState = signal<AgentObjectDefinition | AgentTextDefinition | null>(null);
  get aiAgent(): AgentObjectDefinition | AgentTextDefinition | null { return this.aiAgentState(); }
  set aiAgent(value: AgentObjectDefinition | AgentTextDefinition | null) { this.aiAgentState.set(value); }
  private readonly aiCapabilitiesDisabledState = signal<boolean>(false);
  get aiCapabilitiesDisabled(): boolean { return this.aiCapabilitiesDisabledState(); }
  set aiCapabilitiesDisabled(value: boolean) { this.aiCapabilitiesDisabledState.set(value); }


  codeEditorHelp = `A <b>Code Template</b> is copied into each new mapping — edits here do <em>not</em> affect existing mappings. <b>Shared</b> templates provide globals available in all Smart Functions without any import.<br><br>Shared code is evaluated across all mappings that utilize  <b>Smart Function JavaScript</b> or <b>Substitutions as JavaScript</b> for creating substitutions. The templates <b>Inbound</b> and <b>Outbound</b> are available in the code editor and can be customized according to your requirements per mapping.`;

  constructor(
    private bsModalService: BsModalService,
    private sharedService: SharedService,
    private alertService: AlertService,
    private router: Router,
    private route: ActivatedRoute,
    private bottomDrawerService: BottomDrawerService,
    private aiAgentService: AiAgentService
  ) { }

  async ngOnInit(): Promise<void> {
    this.feature = this.route.snapshot.data['feature'];
    this.determineTemplateTypeFromUrl();
    this.template = this.defaultTemplate;

    await this.updateCodeTemplateEntries();
    if (this.templateType === TemplateType.SHARED) {
      await this.checkAIAgentAvailability();
    }
  }

  /** The shared code is written in Smart Function JavaScript, so the Smart Function agent is used. */
  private async checkAIAgentAvailability(): Promise<void> {
    try {
      const settings = await this.aiAgentService.getAISettings(true);
      if (settings.killSwitch) {
        this.aiCapabilitiesDisabled = true;
        return;
      }
      const serviceConfiguration = await this.sharedService.getServiceConfiguration();
      const agentName = resolveRequiredAgentName(TransformationType.SMART_FUNCTION, serviceConfiguration);
      const agents = await this.aiAgentService.getAIAgents(true);
      this.aiAgent = agents.find(agent => agent.name === agentName) ?? null;
    } catch (error) {
      console.error('Failed to check AI agent deployment:', error);
      this.aiAgent = null;
    }
  }

  readonly readonlyHint = gettext('This template is read-only. Duplicate it to make changes.');
  readonly noAdminHint = gettext('Requires the Dynamic Mapper admin role.');

  /** Discards unsaved edits and restores the code as last loaded or saved. */
  onDiscardChanges(): void {
    if (this.codeTemplateDecoded) {
      this.codeTemplateDecoded.code = this.savedCode;
    }
  }

  /** Collapses the generated metadata comment at the top so the code is visible first. */
  private foldMetadataHeader(): void {
    const editor = this.codeEditor()?.editor;
    const model = editor?.getModel?.();
    if (!editor || !model) return;
    try {
      for (let line = 1; line <= Math.min(model.getLineCount(), 4); line++) {
        if (model.getLineContent(line).trim() === '/**') {
          editor.setSelection({ startLineNumber: line, startColumn: 1, endLineNumber: line, endColumn: 1 });
          editor.getAction('editor.fold')?.run();
          editor.setPosition({ lineNumber: 1, column: 1 });
          break;
        }
      }
    } catch {
      // folding is cosmetic
    }
  }

  get isDirty(): boolean {
    return !!this.codeTemplateDecoded && this.codeTemplateDecoded.code !== this.savedCode;
  }

  /** Only the editable SHARED template (not SYSTEM) can be created/modified with AI. */
  get canUseAI(): boolean {
    return !!this.aiAgent
      && this.codeTemplateDecoded?.templateType === TemplateType.SHARED
      && !this.codeTemplateDecoded.readonly
      && !!this.feature?.userHasMappingAdminRole;
  }

  async onGenerateWithAI(): Promise<void> {
    if (!this.canUseAI || !this.codeTemplateDecoded) return;
    const systemCode = [...this.codeTemplatesDecoded.values()]
      .find(t => t.templateType === TemplateType.SYSTEM)?.code ?? '';
    const drawer = this.bottomDrawerService.openDrawer(SharedCodeAiPromptComponent, {
      initialState: { code: this.codeTemplateDecoded.code, systemCode, aiAgent: this.aiAgent }
    });
    try {
      const result = await drawer.instance.result;
      if (result?.trim()) {
        // Only placed in the editor — the user reviews it and saves explicitly.
        this.codeTemplateDecoded.code = result;
        this.alertService.info(gettext('AI result applied to the editor. Review it and press Save to keep it.'));
      }
    } catch {
      // drawer cancelled
    }
  }

  private determineTemplateTypeFromUrl(): void {
    const url = this.router.url;
    const templateConfigs = [
      {
        pattern: /INBOUND_SMART_FUNCTION/,
        type: TemplateType.INBOUND_SMART_FUNCTION,
        help: `The templates <b>Inbound for Smart Function</b> are available in the code editor and can be customized according to your requirements per mapping. They serve as sample for a predefined Smart Function for data transformation and create payload for Cumulocity API calls. The function <code>function onMessage(msg, context)</code> is called during evaluation at runtime to define the payload.`
      },
      {
        pattern: /OUTBOUND_SMART_FUNCTION/,
        type: TemplateType.OUTBOUND_SMART_FUNCTION,
        help: `The templates <b>Outbound for Smart Function</b> are available in the code editor and can be customized according to your requirements per mapping. They serve as sample for a Smart Function (JavaScript) to create Broker Payload. The function <code>function onMessage(msg, context)</code> is called during evaluation at runtime to define the payload.`
      }
    ];

    const matchedConfig = templateConfigs.find(config => url.match(config.pattern));

    if (matchedConfig) {
      this.templateType = matchedConfig.type;
      this.defaultTemplate = matchedConfig.type.toString();
      this.codeEditorHelp = matchedConfig.help;
    } else {
      this.templateType = TemplateType.SHARED;
      this.defaultTemplate = TemplateType.SHARED.toString();
      this.codeEditorHelp = `A <b>Code Template</b> is copied into each new mapping — edits here do <em>not</em> affect existing mappings. <b>Shared</b> templates provide globals available in all Smart Functions without any import.<br><br>Shared code is evaluated across all mappings that utilize <b>Smart Function JavaScript</b>. The system code shows internal definitions and wrapper classes used at runtime.`;
    }
  }

  refresh() {
    this.updateCodeTemplateEntries();
  }

  ngAfterViewInit(): void {
    this.registerCompletionProvider();
  }

  ngOnDestroy(): void {
    this.completionProviderDisposable?.dispose();
  }

  registerCompletionProvider(): void {
    if (!this.codeEditor() || !this.codeEditor().editor || !this.codeEditor().monaco) {
      return;
    }

    const monaco = this.codeEditor().monaco;

    // Dispose previous provider if exists
    if (this.completionProviderDisposable) {
      this.completionProviderDisposable.dispose();
    }

    if (this.templateType === TemplateType.INBOUND_SMART_FUNCTION ||
        this.templateType === TemplateType.OUTBOUND_SMART_FUNCTION ||
        this.templateType === TemplateType.SHARED ||
        this.templateType === TemplateType.SYSTEM) {
      // The direction drives the onMessage signature and the type of `msg` shown in hovers and
      // completions. Omitting it defaulted every template to INBOUND, so an outbound template
      // documented an inbound msg and the wrong return type.
      const direction = this.templateType === TemplateType.OUTBOUND_SMART_FUNCTION
        ? Direction.OUTBOUND
        : Direction.INBOUND;
      this.completionProviderDisposable = createCompletionProviderFlowFunction(monaco, direction);
    }
  }

  async updateCodeTemplateEntries(): Promise<void> {
    this.isLoading = true;
    const defaultSet = this.getDefaultTemplateSet();
    this.codeTemplates = await this.sharedService.getCodeTemplates();

    this.codeTemplateEntries = Object.entries(this.codeTemplates)
      .map(([key, template]): CodeTemplateEntry => ({
        key,
        name: template.name,
        description: template.description,
        templateType: template.templateType,
        internal: template.internal,
        readonly: template.readonly,
        defaultTemplate: template.defaultTemplate
      }))
      .filter(entry => defaultSet.includes(entry.templateType));

    this.codeTemplateEntries$.next(this.codeTemplateEntries);
    this.decodeCodeTemplates();
    this.onSelectCodeTemplate();
    this.isLoading = false;
  }

  private getDefaultTemplateSet(): string[] {
    const defaultSet = [this.defaultTemplate];
    if (this.defaultTemplate === TemplateType.SHARED.toString()) {
      defaultSet.push(TemplateType.SYSTEM.toString());
    }
    return defaultSet;
  }

  private decodeCodeTemplates(): void {
    // Rebuilt each time: a template deleted since the last refresh must not linger here and stay
    // selectable.
    this.codeTemplatesDecoded = decodeCodeTemplates(this.codeTemplates, base64ToString);
  }

  async onInitSystemCodeTemplate() {
    const modalRef = this.bsModalService.show(ConfirmationModalComponent, {
      initialState: {
        title: gettext('Restore factory templates'),
        message: gettext(
          'This will reset all system code templates (inbound, outbound, smart function) to their factory defaults. Your shared code will NOT be affected. Any customizations made to system templates will be lost. Do you want to proceed?'
        ),
        labels: { ok: 'Restore', cancel: 'Cancel' }
      }
    });

    modalRef.content!.closeSubject.subscribe(async (confirmed: boolean) => {
      if (confirmed) {
        const response = await this.sharedService.runOperation({ operation: Operation.INIT_CODE_TEMPLATES });
        if (response.status === HttpStatusCode.Created) {
          this.alertService.success(gettext('System code templates re-initialized.'));
          await this.updateCodeTemplateEntries();
        } else {
          this.alertService.danger(gettext('Failed to re-initialize system code templates!'));
        }
      }
      modalRef.hide();
    });
  }

  async onSaveCodeTemplate() {
    if (!this.codeTemplateDecoded) return;

    const encodedCode = stringToBase64(this.codeTemplateDecoded.code);
    const response = await this.sharedService.updateCodeTemplate(this.template, {
      ...this.codeTemplateDecoded,
      code: encodedCode
    });

    if (response.ok) {
      this.alertService.success(gettext('Saved code template'));
      await this.updateCodeTemplateEntries();
    } else {
      this.alertService.danger(gettext('Failed to save code template'));
    }
  }

  async onDeleteCodeTemplate() {
    if (!this.codeTemplateDecoded) return;

    const response = await this.sharedService.deleteCodeTemplate(this.template);
    if (response.ok) {
      this.alertService.success(gettext('Deleted code template'));
      this.template = this.defaultTemplate;
      await this.updateCodeTemplateEntries();
    } else {
      this.alertService.danger(gettext('Failed to delete code template'));
    }
  }

  async onRenameCodeTemplate() {
    if (!this.codeTemplateDecoded) return;

    const currentTemplate = this.template;
    await this.openTemplateModal('RENAME', this.codeTemplateDecoded.name, async (updatedTemplate) => {
      this.codeTemplateDecoded.name = updatedTemplate.name!;
      this.codeTemplateDecoded.description = updatedTemplate.description ?? this.codeTemplateDecoded.description;
      const encodedCode = stringToBase64(this.codeTemplateDecoded.code);
      const response = await this.sharedService.updateCodeTemplate(currentTemplate, {
        ...this.codeTemplateDecoded,
        code: encodedCode
      });
      if (response.ok) {
        this.alertService.success(gettext('Updated code template metadata'));
      } else {
        this.alertService.danger(gettext('Failed to update code template metadata'));
      }
    }, currentTemplate, this.codeTemplateDecoded.description);
  }

  async onDuplicateCodeTemplate() {
    if (!this.codeTemplateDecoded) return;

    await this.openTemplateModal('COPY', `${this.codeTemplateDecoded.name} - Copy`, async (updatedTemplate) => {
      const encodedCode = stringToBase64(this.codeTemplateDecoded.code);
      const response = await this.sharedService.createCodeTemplate({
        ...this.codeTemplateDecoded,
        name: updatedTemplate.name!,
        code: encodedCode,
        id: createCustomUuid(),
        internal: false,
        readonly: false,
        // A copy is never the default for its type. `defaultTemplate` means "this is the template
        // a new mapping starts from", and only the template whose id *is* the type name can be
        // that. Inheriting it from the original left two templates of the type claiming it, which
        // makes addMissingInternalTemplates() on the next startup consider the type's default
        // already present and hand the shipped one a UUID id instead of its canonical one.
        defaultTemplate: false
      });
      if (response.ok) {
        this.alertService.success(gettext('Copied code template'));
      } else {
        this.alertService.danger(gettext('Failed to copy code template'));
      }
    });
  }

  private async openTemplateModal(
    action: string,
    defaultName: string,
    onSuccess: (template: Partial<CodeTemplate>) => Promise<void>,
    postActionTemplate?: string,
    defaultDescription?: string
  ): Promise<void> {
    const initialState = {
      action,
      codeTemplate: { name: defaultName, description: defaultDescription ?? '' }
    };

    const modalRef = this.bsModalService.show(ManageTemplateComponent, { initialState });

    modalRef.content!.closeSubject.subscribe(async (codeTemplate: Partial<CodeTemplate>) => {
      if (codeTemplate) {
        await onSuccess(codeTemplate);
      }
      this.template = postActionTemplate ?? this.defaultTemplate;
      await this.updateCodeTemplateEntries();
    });
  }

  onValueCodeChange(value: string) {
    if (!this.codeTemplateDecoded) return;
    this.codeTemplateDecoded.code = value;
  }

  onSelectCodeTemplate(): void {
    // May legitimately miss: the selected key can have been deleted, or the tab's default set can
    // exclude it. Everything downstream already guards on a falsy codeTemplateDecoded.
    this.codeTemplateDecoded = this.codeTemplatesDecoded.get(this.template);
    this.savedCode = this.codeTemplateDecoded?.code ?? '';
    const lines = (this.codeTemplateDecoded?.code ?? '').split('\n').length;
    this.editorOptions = {
      ...this.editorOptions,
      readOnly: !!this.codeTemplateDecoded?.readonly,
      minimap: { enabled: lines > 60 }
    };
    // The editor renders the new code asynchronously.
    setTimeout(() => this.foldMetadataHeader(), 300);
  }

}