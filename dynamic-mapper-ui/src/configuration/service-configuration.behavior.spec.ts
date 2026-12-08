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

import { fakeAsync, flushMicrotasks, TestBed, tick } from '@angular/core/testing';
import { ActivatedRoute, Router } from '@angular/router';
import { AlertService } from '@c8y/ngx-components';
import { BsModalService } from 'ngx-bootstrap/modal';
import { Subject } from 'rxjs';
import '../shared';
import { AiAgentService } from '../mapping/core/ai-agent.service';
import { Operation, SharedService } from '../shared';
import { ServiceConfiguration } from '../shared/configuration/configuration.model';
import { ServiceConfigurationComponent } from './service-configuration.component';

/**
 * Load, dirty tracking, save, cache operations and AI agent discovery of the service configuration page.
 * Class-only: the component is built in an injection context, its template is never rendered.
 */
describe('ServiceConfigurationComponent behavior', () => {
  const STORAGE_KEY = 'dynamic-mapper.serviceConfiguration.expertMode';
  let shared: jasmine.SpyObj<SharedService>;
  let alert: jasmine.SpyObj<AlertService>;
  let ai: jasmine.SpyObj<AiAgentService>;
  let modal: jasmine.SpyObj<BsModalService>;
  let router: { url: string };
  let loaded: ServiceConfiguration;

  function create(): ServiceConfigurationComponent {
    return TestBed.runInInjectionContext(() => new ServiceConfigurationComponent());
  }

  beforeEach(() => {
    localStorage.removeItem(STORAGE_KEY);
    loaded = {
      logPayload: false,
      maxCPUTimeMS: 5000,
      pipelineTimeoutMS: 8000,
      inventoryFragmentsToCache: ['type', 'sparkPlugB_NBIRTH', 'c8y_IsDevice'],
      jsonataAgent: 'agentA'
    } as ServiceConfiguration;
    shared = jasmine.createSpyObj<SharedService>('SharedService', [
      'getServiceConfiguration',
      'updateServiceConfiguration',
      'runOperation'
    ]);
    shared.getServiceConfiguration.and.callFake(async () => loaded);
    alert = jasmine.createSpyObj<AlertService>('AlertService', ['success', 'danger']);
    ai = jasmine.createSpyObj<AiAgentService>('AiAgentService', ['getAISettings', 'getAIAgents']);
    ai.getAISettings.and.resolveTo({ killSwitch: false });
    ai.getAIAgents.and.resolveTo([{ name: 'agentB' }, { name: 'agentC' }] as never);
    modal = jasmine.createSpyObj<BsModalService>('BsModalService', ['show']);
    router = { url: '/sag-ps-pkg-dynamic-mapping/serviceConfiguration' };
    TestBed.configureTestingModule({
      providers: [
        { provide: SharedService, useValue: shared },
        { provide: AlertService, useValue: alert },
        { provide: AiAgentService, useValue: ai },
        { provide: BsModalService, useValue: modal },
        { provide: Router, useValue: router },
        { provide: ActivatedRoute, useValue: { snapshot: { data: { feature: { userHasMappingAdminRole: true } } } } }
      ]
    });
  });

  afterEach(() => localStorage.removeItem(STORAGE_KEY));

  describe('ngOnInit / loadData', () => {
    it('loads the configuration, hides sparkplug birth fragments and starts clean', async () => {
      const component = create();

      await component.ngOnInit();

      expect(component.feature).toEqual({ userHasMappingAdminRole: true } as never);
      expect(component.inventoryFragmentsList).toEqual(['type', 'c8y_IsDevice']);
      expect(component.serviceForm.get('maxCPUTimeMS').value).toBe(5000);
      expect(component.serviceForm.get('logPayload').value).toBeFalse();
      expect(component.isDirty).toBeFalse();
      component.ngOnDestroy();
    });

    it('is not dirty before the configuration has loaded, so Save stays disabled', () => {
      const component = create();

      expect(component.isDirty).toBeFalse();
      component.ngOnDestroy();
    });

    it('shows one empty row when no fragments are configured', async () => {
      loaded.inventoryFragmentsToCache = undefined;
      const component = create();

      await component.ngOnInit();

      expect(component.inventoryFragmentsList).toEqual(['']);
      component.ngOnDestroy();
    });

    it('restores the stored expert mode', async () => {
      localStorage.setItem(STORAGE_KEY, 'true');
      const component = create();
      await component.ngOnInit();
      expect(component.expertMode).toBeTrue();
      component.ngOnDestroy();
    });

    it('picks the settings tab from the URL, keeping the pre-6.5 logging path working', async () => {
      const expectations: [string, string][] = [
        ['/x/serviceConfiguration/processing', 'processing'],
        ['/x/serviceConfiguration/ai', 'ai'],
        ['/x/serviceConfiguration/caching', 'caching'],
        ['/x/serviceConfiguration/monitoring', 'monitoring'],
        ['/x/serviceConfiguration/logging', 'monitoring'],
        ['/x/serviceConfiguration', 'general']
      ];
      for (const [url, section] of expectations) {
        router.url = url;
        const component = create();
        await component.ngOnInit();
        expect(component.section).withContext(url).toBe(section);
        component.ngOnDestroy();
      }
    });
  });

  describe('fragment list and dirty tracking', () => {
    it('becomes dirty when a fragment is added and filled, and clean again when removed', async () => {
      const component = create();
      await component.ngOnInit();

      component.addFragment();
      expect(component.isDirty).withContext('empty row is ignored').toBeFalse();
      component.inventoryFragmentsList[2] = 'myFragment';
      expect(component.isDirty).toBeTrue();

      component.removeFragment(2);
      expect(component.isDirty).toBeFalse();
      component.ngOnDestroy();
    });

    it('keeps one empty row when the last fragment is removed', async () => {
      loaded.inventoryFragmentsToCache = ['type'];
      const component = create();
      await component.ngOnInit();

      component.removeFragment(0);

      expect(component.inventoryFragmentsList).toEqual(['']);
      component.ngOnDestroy();
    });

    it('announces add and remove for screen readers, then clears the message', fakeAsync(() => {
      const component = create();
      component.addFragment();
      expect(component.fragmentLiveMessage()).toBe('Item added');
      component.removeFragment(0);
      expect(component.fragmentLiveMessage()).toBe('Item removed');
      tick(1000);
      expect(component.fragmentLiveMessage()).toBe('');
    }));

    it('becomes dirty when a form value changes', async () => {
      const component = create();
      await component.ngOnInit();
      component.serviceForm.patchValue({ maxProcessingAttempts: 9 });
      expect(component.isDirty).toBeTrue();
      component.ngOnDestroy();
    });

    it('trackByFragmentFn tracks by index', () => {
      expect(create().trackByFragmentFn(7, 'x')).toBe(7);
    });
  });

  describe('save', () => {
    it('refuses to save when the pipeline timeout does not exceed the CPU budget', async () => {
      const component = create();
      await component.ngOnInit();
      component.serviceForm.patchValue({ maxCPUTimeMS: 9000, pipelineTimeoutMS: 9000 });

      expect(component.pipelineTimeoutInvalid).toBeTrue();
      await component.clickedSaveServiceConfiguration();

      expect(shared.updateServiceConfiguration).not.toHaveBeenCalled();
      expect(alert.danger).toHaveBeenCalledWith('The processing timeout must be greater than the CPU time limit.');
      component.ngOnDestroy();
    });

    it('sends trimmed fragments without sparkplug births and turns blank agents into undefined', async () => {
      const component = create();
      await component.ngOnInit();
      component.inventoryFragmentsList = ['  type ', '', 'sparkPlugB_DBIRTH', 'extra'];
      component.serviceForm.patchValue({ jsonataAgent: '  agentA  ', javaScriptAgent: '   ', smartFunctionAgent: '' });
      shared.updateServiceConfiguration.and.resolveTo({ status: 201 } as never);

      await component.clickedSaveServiceConfiguration();

      const sent = shared.updateServiceConfiguration.calls.mostRecent().args[0] as ServiceConfiguration;
      expect(sent.inventoryFragmentsToCache).toEqual(['type', 'extra']);
      expect(sent.jsonataAgent).toBe('agentA');
      expect(sent.javaScriptAgent).toBeUndefined();
      expect(sent.smartFunctionAgent).toBeUndefined();
      expect(alert.success).toHaveBeenCalledWith('Update successful');
      expect(component.isDirty).withContext('snapshot refreshed after save').toBeFalse();
      component.ngOnDestroy();
    });

    it('reports a failed save and stays dirty', async () => {
      const component = create();
      await component.ngOnInit();
      component.serviceForm.patchValue({ maxProcessingAttempts: 3 });
      shared.updateServiceConfiguration.and.resolveTo({ status: 500 } as never);

      await component.clickedSaveServiceConfiguration();

      expect(alert.danger).toHaveBeenCalledWith('Failed to update service configuration');
      expect(alert.success).not.toHaveBeenCalled();
      expect(component.isDirty).toBeTrue();
      component.ngOnDestroy();
    });
  });

  describe('operations', () => {
    it('clears each cache with its own cache id', async () => {
      shared.runOperation.and.resolveTo({ status: 201 } as never);
      const component = create();
      await component.clickedClearInboundExternalIdCache();
      await component.clickedClearOutboundExternalIdCache();
      await component.clickedClearInventoryCache();
      await component.clickedClearFlowStateCache();

      expect(shared.runOperation.calls.allArgs().map(a => a[0])).toEqual([
        { operation: Operation.CLEAR_CACHE, parameter: { cacheId: 'INBOUND_ID_CACHE' } },
        { operation: Operation.CLEAR_CACHE, parameter: { cacheId: 'OUTBOUND_ID_CACHE' } },
        { operation: Operation.CLEAR_CACHE, parameter: { cacheId: 'INVENTORY_CACHE' } },
        { operation: Operation.CLEAR_CACHE, parameter: { cacheId: 'FLOW_STATE_CACHE' } }
      ]);
      expect(alert.success).toHaveBeenCalledTimes(4);
    });

    it('reports a failed cache clear', async () => {
      shared.runOperation.and.resolveTo({ status: 500 } as never);
      await create().clickedClearInventoryCache();
      expect(alert.danger).toHaveBeenCalledWith('Failed to clear cache!');
      expect(alert.success).not.toHaveBeenCalled();
    });

    it('rotates the GraalVM engine and reports the outcome', async () => {
      const component = create();
      shared.runOperation.and.resolveTo({ status: 201 } as never);
      await component.clickedRotateGraalVMEngine();
      expect(shared.runOperation).toHaveBeenCalledWith({ operation: Operation.ROTATE_GRAALVM_ENGINE });
      expect(alert.success).toHaveBeenCalledWith('GraalVM Engine rotation triggered.');

      shared.runOperation.and.resolveTo({ status: 400 } as never);
      await component.clickedRotateGraalVMEngine();
      expect(alert.danger).toHaveBeenCalledWith('Failed to rotate GraalVM Engine!');
    });

    it('reports a failed export when the configuration cannot be read', async () => {
      shared.getServiceConfiguration.and.rejectWith(new Error('boom'));
      await create().clickedExportServiceConfiguration();
      expect(alert.danger).toHaveBeenCalledWith('Failed to export the service configuration');
    });
  });

  describe('import', () => {
    function openImport() {
      const closeSubject = new Subject<boolean>();
      const hide = jasmine.createSpy('hide');
      modal.show.and.returnValue({ content: { closeSubject }, hide } as never);
      return { closeSubject, hide };
    }

    it('reloads the form after a successful import and closes the modal', fakeAsync(() => {
      const component = create();
      component.ngOnInit();
      flushMicrotasks();
      const { closeSubject, hide } = openImport();
      component.clickedImportServiceConfiguration();
      loaded = { ...loaded, maxCPUTimeMS: 1234, pipelineTimeoutMS: 9999 };

      closeSubject.next(true);
      flushMicrotasks();

      expect(component.serviceForm.get('maxCPUTimeMS').value).toBe(1234);
      expect(hide).toHaveBeenCalled();
      component.ngOnDestroy();
    }));

    it('only closes the modal when the import was cancelled', fakeAsync(() => {
      const component = create();
      component.ngOnInit();
      flushMicrotasks();
      const { closeSubject, hide } = openImport();
      component.clickedImportServiceConfiguration();
      shared.getServiceConfiguration.calls.reset();

      closeSubject.next(false);
      flushMicrotasks();

      expect(shared.getServiceConfiguration).not.toHaveBeenCalled();
      expect(hide).toHaveBeenCalled();
      component.ngOnDestroy();
    }));

    it('stops listening to the modal after destroy', fakeAsync(() => {
      const component = create();
      component.ngOnInit();
      flushMicrotasks();
      const { closeSubject, hide } = openImport();
      component.clickedImportServiceConfiguration();
      component.ngOnDestroy();

      closeSubject.next(true);
      flushMicrotasks();

      expect(hide).not.toHaveBeenCalled();
    }));
  });

  describe('AI agents', () => {
    it('lists the deployed agents and flags the AI agent as deployed', async () => {
      const component = create();
      await component.ngOnInit();
      await Promise.resolve();
      await Promise.resolve();

      expect(component.agents$.value).toEqual(['agentB', 'agentC']);
      expect(component.aiAgentDeployed).toBeTrue();
      expect(component.aiCapabilitiesDisabled).toBeFalse();
      component.ngOnDestroy();
    });

    it('lists no agents and flags capabilities disabled when the kill switch is on', async () => {
      ai.getAISettings.and.resolveTo({ killSwitch: true });
      const component = create();
      await component.ngOnInit();
      await Promise.resolve();
      await Promise.resolve();

      expect(ai.getAIAgents).not.toHaveBeenCalled();
      expect(component.agents$.value).toEqual([]);
      expect(component.aiCapabilitiesDisabled).toBeTrue();
      expect(component.aiAgentDeployed).toBeFalse();
      component.ngOnDestroy();
    });

    it('treats a failing agent lookup as "no agent" without disabling AI', async () => {
      spyOn(console, 'error');
      ai.getAISettings.and.rejectWith(new Error('403'));
      const component = create();
      await component.ngOnInit();
      await Promise.resolve();
      await Promise.resolve();

      expect(component.agents$.value).toEqual([]);
      expect(component.aiAgentDeployed).toBeFalse();
      expect(component.aiCapabilitiesDisabled).toBeFalse();
      expect(console.error).toHaveBeenCalled();
      component.ngOnDestroy();
    });

    it('keeps a saved agent in the options even when it is no longer deployed', async () => {
      const component = create();
      await component.ngOnInit();
      await Promise.resolve();
      await Promise.resolve();

      // 'agentA' is saved but not listed
      expect(component.agentOptions('jsonataAgent')).toEqual(['agentA', 'agentB', 'agentC']);
      component.serviceForm.patchValue({ jsonataAgent: 'agentB' });
      expect(component.agentOptions('jsonataAgent')).toEqual(['agentB', 'agentC']);
      component.serviceForm.patchValue({ jsonataAgent: '' });
      expect(component.agentOptions('jsonataAgent')).toEqual(['agentB', 'agentC']);
      component.ngOnDestroy();
    });
  });
});
