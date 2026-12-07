/*
 * Copyright (c) 2022-2026 Cumulocity GmbH.
 *
 * SPDX-License-Identifier: Apache-2.0
 */

import { NO_ERRORS_SCHEMA } from '@angular/core';
import { fakeAsync, flushMicrotasks, TestBed } from '@angular/core/testing';
import { ActivatedRoute, Router } from '@angular/router';
import { AlertService, BottomDrawerService } from '@c8y/ngx-components';
import { BsModalService } from 'ngx-bootstrap/modal';
import { Subject } from 'rxjs';
import { Feature, Operation } from '../../shared';
import { CodeTemplate, CodeTemplateMap, TemplateType } from '../../shared/configuration/configuration.model';
import { stringToBase64 } from '../../shared/mapping/util';
import { SharedService } from '../../shared/service/shared.service';
import { AiAgentService } from '../../mapping/core/ai-agent.service';
import { CodeTemplateComponent } from './code-template.component';

function tpl(over: Partial<CodeTemplate> = {}): CodeTemplate {
  return {
    id: 'ignored', name: 'T', templateType: TemplateType.SHARED, code: stringToBase64('code'),
    internal: false, readonly: false, defaultTemplate: false, ...over
  } as CodeTemplate;
}

describe('CodeTemplateComponent', () => {
  let shared: jasmine.SpyObj<SharedService>;
  let alert: jasmine.SpyObj<AlertService>;
  let modals: jasmine.SpyObj<BsModalService>;
  let drawers: jasmine.SpyObj<BottomDrawerService>;
  let ai: jasmine.SpyObj<AiAgentService>;
  let feature: Partial<Feature>;
  let url: string;
  let templates: CodeTemplateMap;

  function create(): CodeTemplateComponent {
    return TestBed.createComponent(CodeTemplateComponent).componentInstance;
  }
  async function init(): Promise<CodeTemplateComponent> {
    const c = create();
    await c.ngOnInit();
    return c;
  }
  function modal(): { closeSubject: Subject<Partial<CodeTemplate> | boolean>; hide: jasmine.Spy } {
    const closeSubject = new Subject<Partial<CodeTemplate> | boolean>();
    const hide = jasmine.createSpy('hide');
    modals.show.and.returnValue({ content: { closeSubject }, hide } as never);
    return { closeSubject, hide };
  }

  beforeEach(() => {
    url = '/configuration/shared';
    feature = { userHasMappingAdminRole: true };
    templates = {
      SHARED: tpl({ name: 'Shared', templateType: TemplateType.SHARED, defaultTemplate: true, code: stringToBase64('shared code') }),
      SYSTEM: tpl({ name: 'System', templateType: TemplateType.SYSTEM, readonly: true, internal: true, code: stringToBase64('system code') }),
      custom: tpl({ name: 'Custom', templateType: TemplateType.SHARED, code: stringToBase64('custom code') }),
      INBOUND_SMART_FUNCTION: tpl({ name: 'In', templateType: TemplateType.INBOUND_SMART_FUNCTION })
    };
    shared = jasmine.createSpyObj<SharedService>('SharedService', [
      'getCodeTemplates', 'updateCodeTemplate', 'deleteCodeTemplate', 'createCodeTemplate', 'runOperation',
      'getServiceConfiguration'
    ]);
    shared.getCodeTemplates.and.callFake(() => Promise.resolve(templates));
    shared.updateCodeTemplate.and.resolveTo({ ok: true } as Response);
    shared.deleteCodeTemplate.and.resolveTo({ ok: true } as Response);
    shared.createCodeTemplate.and.resolveTo({ ok: true } as Response);
    shared.getServiceConfiguration.and.resolveTo({ smartFunctionAgent: 'sf-agent' } as never);
    alert = jasmine.createSpyObj<AlertService>('AlertService', ['success', 'danger', 'info']);
    modals = jasmine.createSpyObj<BsModalService>('BsModalService', ['show']);
    drawers = jasmine.createSpyObj<BottomDrawerService>('BottomDrawerService', ['openDrawer']);
    ai = jasmine.createSpyObj<AiAgentService>('AiAgentService', ['getAISettings', 'getAIAgents']);
    ai.getAISettings.and.resolveTo({ killSwitch: false } as never);
    ai.getAIAgents.and.resolveTo([{ name: 'other' }, { name: 'sf-agent' }] as never);
    const router = { get url() { return url; } };

    TestBed.configureTestingModule({
      imports: [CodeTemplateComponent],
      providers: [
        { provide: SharedService, useValue: shared },
        { provide: AlertService, useValue: alert },
        { provide: BsModalService, useValue: modals },
        { provide: BottomDrawerService, useValue: drawers },
        { provide: AiAgentService, useValue: ai },
        { provide: Router, useValue: router },
        { provide: ActivatedRoute, useFactory: () => ({ snapshot: { data: { feature } } }) }
      ]
    });
    TestBed.overrideComponent(CodeTemplateComponent, {
      set: { imports: [], providers: [], schemas: [NO_ERRORS_SCHEMA], template: '<div></div>' }
    });
  });

  describe('which templates are shown', () => {
    it('shows shared and system templates on the shared page and selects the shared default', async () => {
      const c = await init();

      expect(c.templateType).toBe(TemplateType.SHARED);
      expect(c.codeTemplateEntries.map(e => e.key)).toEqual(['SHARED', 'SYSTEM', 'custom']);
      expect(c.template).toBe('SHARED');
      expect(c.codeTemplateDecoded!.code).toBe('shared code');
      expect(c.isLoading).toBeFalse();
    });

    it('shows only the inbound smart function templates on that page', async () => {
      url = '/configuration/INBOUND_SMART_FUNCTION';
      const c = await init();

      expect(c.templateType).toBe(TemplateType.INBOUND_SMART_FUNCTION);
      expect(c.codeTemplateEntries.map(e => e.key)).toEqual(['INBOUND_SMART_FUNCTION']);
      expect(c.codeEditorHelp).toContain('Inbound for Smart Function');
    });

    it('recognises the outbound page and does not look for an AI agent there', async () => {
      url = '/configuration/OUTBOUND_SMART_FUNCTION';
      templates['OUTBOUND_SMART_FUNCTION'] = tpl({ templateType: TemplateType.OUTBOUND_SMART_FUNCTION });
      const c = await init();

      expect(c.templateType).toBe(TemplateType.OUTBOUND_SMART_FUNCTION);
      expect(c.codeEditorHelp).toContain('Outbound for Smart Function');
      expect(ai.getAISettings).not.toHaveBeenCalled();
    });

    it('emits the entry list for the grid and keeps descriptive fields', async () => {
      templates['custom'].description = 'desc';
      const c = await init();
      const seen = c.codeTemplateEntries$.getValue();

      expect(seen).toBe(c.codeTemplateEntries);
      expect(seen.find(e => e.key === 'custom')).toEqual({
        key: 'custom', name: 'Custom', description: 'desc', templateType: TemplateType.SHARED,
        internal: false, readonly: false, defaultTemplate: false
      });
    });

    it('does not keep a template that was deleted since the last refresh', async () => {
      const c = await init();
      c.template = 'custom';
      c.onSelectCodeTemplate();
      delete templates['custom'];

      await c.updateCodeTemplateEntries();

      expect(c.codeTemplatesDecoded.has('custom')).toBeFalse();
      expect(c.codeTemplateDecoded).toBeUndefined();
      expect(c.isDirty).toBeFalse();
    });
  });

  describe('selection and editing', () => {
    it('makes the editor read-only for read-only templates', async () => {
      const c = await init();

      c.template = 'SYSTEM';
      c.onSelectCodeTemplate();
      expect(c.editorOptions.readOnly).toBeTrue();

      c.template = 'custom';
      c.onSelectCodeTemplate();
      expect(c.editorOptions.readOnly).toBeFalse();
      expect(c.editorOptions.language).toBe('javascript');
    });

    it('is dirty exactly while the editor differs from the saved code', async () => {
      const c = await init();
      expect(c.isDirty).toBeFalse();

      c.onValueCodeChange('changed');
      expect(c.isDirty).toBeTrue();

      c.onValueCodeChange('shared code');
      expect(c.isDirty).toBeFalse();
    });

    it('ignores edits when nothing is selected', async () => {
      const c = await init();
      c.template = 'gone';
      c.onSelectCodeTemplate();

      expect(() => c.onValueCodeChange('x')).not.toThrow();
      expect(c.codeTemplateDecoded).toBeUndefined();
    });

    it('does not register a completion provider without an editor', async () => {
      const c = await init();

      expect(() => c.registerCompletionProvider()).not.toThrow();
      expect(() => c.ngOnDestroy()).not.toThrow();
    });

    it('refresh() reloads the templates', async () => {
      const c = await init();
      shared.getCodeTemplates.calls.reset();

      c.refresh();
      await Promise.resolve();

      expect(shared.getCodeTemplates).toHaveBeenCalledTimes(1);
    });
  });

  describe('saving', () => {
    it('sends the edited code base64-encoded under the selected key and reloads', async () => {
      const c = await init();
      c.template = 'custom';
      c.onSelectCodeTemplate();
      c.onValueCodeChange('new code ✓');
      shared.getCodeTemplates.calls.reset();

      await c.onSaveCodeTemplate();

      const [key, body] = shared.updateCodeTemplate.calls.mostRecent().args;
      expect(key).toBe('custom');
      expect(body.code).toBe(stringToBase64('new code ✓'));
      expect(body.name).toBe('Custom');
      expect(alert.success).toHaveBeenCalledOnceWith('Saved code template');
      expect(shared.getCodeTemplates).toHaveBeenCalledTimes(1);
    });

    it('reports a failed save and does not reload', async () => {
      const c = await init();
      shared.updateCodeTemplate.and.resolveTo({ ok: false } as Response);
      shared.getCodeTemplates.calls.reset();

      await c.onSaveCodeTemplate();

      expect(alert.danger).toHaveBeenCalledOnceWith('Failed to save code template');
      expect(shared.getCodeTemplates).not.toHaveBeenCalled();
    });

    it('does nothing without a selected template', async () => {
      const c = await init();
      c.template = 'gone';
      c.onSelectCodeTemplate();

      await c.onSaveCodeTemplate();
      await c.onDeleteCodeTemplate();
      await c.onRenameCodeTemplate();
      await c.onDuplicateCodeTemplate();

      expect(shared.updateCodeTemplate).not.toHaveBeenCalled();
      expect(shared.deleteCodeTemplate).not.toHaveBeenCalled();
      expect(modals.show).not.toHaveBeenCalled();
    });
  });

  describe('deleting', () => {
    it('deletes the selected template and falls back to the default one', async () => {
      const c = await init();
      c.template = 'custom';
      c.onSelectCodeTemplate();

      await c.onDeleteCodeTemplate();

      expect(shared.deleteCodeTemplate).toHaveBeenCalledOnceWith('custom');
      expect(alert.success).toHaveBeenCalledOnceWith('Deleted code template');
      expect(c.template).toBe('SHARED');
    });

    it('keeps the selection when deleting fails', async () => {
      const c = await init();
      c.template = 'custom';
      c.onSelectCodeTemplate();
      shared.deleteCodeTemplate.and.resolveTo({ ok: false } as Response);

      await c.onDeleteCodeTemplate();

      expect(alert.danger).toHaveBeenCalledOnceWith('Failed to delete code template');
      expect(c.template).toBe('custom');
    });
  });

  describe('rename and duplicate', () => {
    async function selected(key: string): Promise<CodeTemplateComponent> {
      const c = await init();
      c.template = key;
      c.onSelectCodeTemplate();
      return c;
    }

    it('opens the rename dialog pre-filled and saves the new name and description, keeping the selection', fakeAsync(() => {
      const { closeSubject } = modal();
      let c!: CodeTemplateComponent;
      selected('custom').then(x => (c = x));
      flushMicrotasks();

      c.onRenameCodeTemplate();
      flushMicrotasks();
      expect(modals.show.calls.mostRecent().args[1]).toEqual({
        initialState: { action: 'RENAME', codeTemplate: { name: 'Custom', description: '' } }
      } as never);

      closeSubject.next({ name: 'Renamed', description: 'new d' });
      flushMicrotasks();

      const [key, body] = shared.updateCodeTemplate.calls.mostRecent().args;
      expect(key).toBe('custom');
      expect(body.name).toBe('Renamed');
      expect(body.description).toBe('new d');
      expect(body.code).toBe(stringToBase64('custom code'));
      expect(alert.success).toHaveBeenCalledOnceWith('Updated code template metadata');
      expect(c.template).toBe('custom');
    }));

    it('reports a failed rename', fakeAsync(() => {
      const { closeSubject } = modal();
      shared.updateCodeTemplate.and.resolveTo({ ok: false } as Response);
      let c!: CodeTemplateComponent;
      selected('custom').then(x => (c = x));
      flushMicrotasks();

      c.onRenameCodeTemplate();
      flushMicrotasks();
      closeSubject.next({ name: 'X' });
      flushMicrotasks();

      expect(alert.danger).toHaveBeenCalledOnceWith('Failed to update code template metadata');
    }));

    it('does not save anything when the rename dialog is cancelled, but returns to the default', fakeAsync(() => {
      const { closeSubject } = modal();
      let c!: CodeTemplateComponent;
      selected('custom').then(x => (c = x));
      flushMicrotasks();

      c.onRenameCodeTemplate();
      flushMicrotasks();
      closeSubject.next(undefined as never);
      flushMicrotasks();

      expect(shared.updateCodeTemplate).not.toHaveBeenCalled();
      expect(c.template).toBe('custom');
    }));

    it('creates a duplicate as a plain, non-default copy with its own id', fakeAsync(() => {
      const { closeSubject } = modal();
      let c!: CodeTemplateComponent;
      selected('SYSTEM').then(x => (c = x));
      flushMicrotasks();

      c.onDuplicateCodeTemplate();
      flushMicrotasks();
      expect(modals.show.calls.mostRecent().args[1]).toEqual({
        initialState: { action: 'COPY', codeTemplate: { name: 'System - Copy', description: '' } }
      } as never);
      closeSubject.next({ name: 'My copy' });
      flushMicrotasks();

      const created = shared.createCodeTemplate.calls.mostRecent().args[0];
      expect(created.name).toBe('My copy');
      expect(created.code).toBe(stringToBase64('system code'));
      expect(created.id).not.toBe('SYSTEM');
      expect(created.internal).toBeFalse();
      expect(created.readonly).toBeFalse();
      expect(created.defaultTemplate).toBeFalse();
      expect(alert.success).toHaveBeenCalledOnceWith('Copied code template');
      expect(c.template).toBe('SHARED');
    }));

    it('reports a failed copy', fakeAsync(() => {
      const { closeSubject } = modal();
      shared.createCodeTemplate.and.resolveTo({ ok: false } as Response);
      let c!: CodeTemplateComponent;
      selected('custom').then(x => (c = x));
      flushMicrotasks();

      c.onDuplicateCodeTemplate();
      flushMicrotasks();
      closeSubject.next({ name: 'x' });
      flushMicrotasks();

      expect(alert.danger).toHaveBeenCalledOnceWith('Failed to copy code template');
    }));
  });

  describe('re-initializing system templates', () => {
    it('runs the operation after confirmation, reports success and reloads', fakeAsync(() => {
      const { closeSubject, hide } = modal();
      shared.runOperation.and.resolveTo({ status: 201 } as never);
      let c!: CodeTemplateComponent;
      init().then(x => (c = x));
      flushMicrotasks();
      shared.getCodeTemplates.calls.reset();

      c.onInitSystemCodeTemplate();
      closeSubject.next(true);
      flushMicrotasks();

      expect(shared.runOperation).toHaveBeenCalledOnceWith({ operation: Operation.INIT_CODE_TEMPLATES });
      expect(alert.success).toHaveBeenCalledOnceWith('System code templates re-initialized.');
      expect(shared.getCodeTemplates).toHaveBeenCalledTimes(1);
      expect(hide).toHaveBeenCalledTimes(1);
    }));

    it('reports a failure when the backend does not answer 201', fakeAsync(() => {
      const { closeSubject } = modal();
      shared.runOperation.and.resolveTo({ status: 500 } as never);
      let c!: CodeTemplateComponent;
      init().then(x => (c = x));
      flushMicrotasks();

      c.onInitSystemCodeTemplate();
      closeSubject.next(true);
      flushMicrotasks();

      expect(alert.danger).toHaveBeenCalledOnceWith('Failed to re-initialize system code templates!');
    }));

    it('does nothing when the user declines, but still closes the dialog', fakeAsync(() => {
      const { closeSubject, hide } = modal();
      let c!: CodeTemplateComponent;
      init().then(x => (c = x));
      flushMicrotasks();

      c.onInitSystemCodeTemplate();
      closeSubject.next(false);
      flushMicrotasks();

      expect(shared.runOperation).not.toHaveBeenCalled();
      expect(hide).toHaveBeenCalledTimes(1);
    }));
  });

  describe('AI generation', () => {
    it('finds the configured Smart Function agent on the shared page', async () => {
      const c = await init();

      expect(c.aiAgent).toEqual({ name: 'sf-agent' } as never);
      expect(c.aiCapabilitiesDisabled).toBeFalse();
    });

    it('disables AI when the kill switch is on, without looking up agents', async () => {
      ai.getAISettings.and.resolveTo({ killSwitch: true } as never);
      const c = await init();

      expect(c.aiCapabilitiesDisabled).toBeTrue();
      expect(c.aiAgent).toBeNull();
      expect(ai.getAIAgents).not.toHaveBeenCalled();
    });

    it('has no agent when the configured one is not deployed', async () => {
      shared.getServiceConfiguration.and.resolveTo({ smartFunctionAgent: 'missing' } as never);
      const c = await init();

      expect(c.aiAgent).toBeNull();
    });

    it('logs and has no agent when the lookup fails', async () => {
      spyOn(console, 'error');
      ai.getAIAgents.and.rejectWith(new Error('x'));
      const c = await init();

      expect(c.aiAgent).toBeNull();
      expect(console.error).toHaveBeenCalledTimes(1);
    });

    it('allows AI only for an editable shared template, with an agent and the admin role', async () => {
      const c = await init();
      expect(c.canUseAI).toBeTrue();

      c.template = 'SYSTEM';
      c.onSelectCodeTemplate();
      expect(c.canUseAI).toBeFalse();

      c.template = 'SHARED';
      c.onSelectCodeTemplate();
      c.feature = { userHasMappingAdminRole: false } as Feature;
      expect(c.canUseAI).toBeFalse();

      c.feature = { userHasMappingAdminRole: true } as Feature;
      c.aiAgent = null;
      expect(c.canUseAI).toBeFalse();
    });

    it('puts the AI result in the editor without saving, handing the drawer code and system code', async () => {
      const c = await init();
      drawers.openDrawer.and.returnValue({ instance: { result: Promise.resolve('  generated  ') } } as never);

      await c.onGenerateWithAI();

      expect(drawers.openDrawer.calls.mostRecent().args[1]).toEqual({
        initialState: { code: 'shared code', systemCode: 'system code', aiAgent: { name: 'sf-agent' } }
      } as never);
      expect(c.codeTemplateDecoded!.code).toBe('  generated  ');
      expect(c.isDirty).toBeTrue();
      expect(shared.updateCodeTemplate).not.toHaveBeenCalled();
      expect(alert.info).toHaveBeenCalledTimes(1);
    });

    it('leaves the editor alone for a blank result or a cancelled drawer', async () => {
      const c = await init();

      drawers.openDrawer.and.returnValue({ instance: { result: Promise.resolve('   ') } } as never);
      await c.onGenerateWithAI();
      drawers.openDrawer.and.returnValue({ instance: { result: Promise.reject(new Error('cancel')) } } as never);
      await c.onGenerateWithAI();

      expect(c.codeTemplateDecoded!.code).toBe('shared code');
      expect(alert.info).not.toHaveBeenCalled();
    });

    it('does not open the drawer when AI is not allowed', async () => {
      const c = await init();
      c.aiAgent = null;

      await c.onGenerateWithAI();

      expect(drawers.openDrawer).not.toHaveBeenCalled();
    });
  });
});
