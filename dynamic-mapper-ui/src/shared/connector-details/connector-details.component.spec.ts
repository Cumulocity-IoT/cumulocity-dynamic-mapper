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

import { ChangeDetectorRef } from '@angular/core';
import { TestBed } from '@angular/core/testing';
import { ActivatedRoute } from '@angular/router';
import { AlertService, BottomDrawerService } from '@c8y/ngx-components';
import { BehaviorSubject, of, Subject } from 'rxjs';
import '../index';
import { ConnectorConfiguration, ConnectorSpecification, Direction, SharedService } from '..';
import { ConnectorConfigurationService } from '../service/connector-configuration.service';
import { ConnectorLogService } from '../service/connector-log.service';
import { ConnectorStatusEvent } from './connector-log.model';
import { ConnectorDetailsComponent } from './connector-details.component';

describe('ConnectorDetailsComponent', () => {
  let logs: jasmine.SpyObj<ConnectorLogService>;
  let configs: jasmine.SpyObj<ConnectorConfigurationService>;
  let shared: jasmine.SpyObj<SharedService>;
  let alert: jasmine.SpyObj<AlertService>;
  let drawers: jasmine.SpyObj<BottomDrawerService>;
  let cdr: jasmine.SpyObj<ChangeDetectorRef>;
  let routeData: BehaviorSubject<{ connector: ConnectorConfiguration }>;
  let polled: Subject<ConnectorConfiguration[]>;
  let statusLogs: Subject<ConnectorStatusEvent[]>;

  const connector = (identifier: string, enabled = false) =>
    ({ identifier, name: identifier, enabled, connectorType: 'MQTT', properties: {} }) as unknown as ConnectorConfiguration;
  const spec = { connectorType: 'MQTT' } as unknown as ConnectorSpecification;

  function create(paramIdentifier: string | null = 'c1'): ConnectorDetailsComponent {
    TestBed.overrideProvider(ActivatedRoute, {
      useValue: {
        snapshot: { paramMap: { get: () => paramIdentifier } },
        data: routeData
      }
    });
    return TestBed.runInInjectionContext(() => new ConnectorDetailsComponent());
  }

  beforeEach(() => {
    routeData = new BehaviorSubject({ connector: connector('c1') });
    polled = new Subject();
    statusLogs = new Subject();
    logs = jasmine.createSpyObj<ConnectorLogService>('ConnectorLogService', [
      'startConnectorStatusLogs',
      'stopConnectorStatusLogs',
      'updateStatusLogs',
      'getStatusLogs'
    ]);
    logs.getStatusLogs.and.returnValue(statusLogs);
    configs = jasmine.createSpyObj<ConnectorConfigurationService>('ConnectorConfigurationService', [
      'getSpecifications',
      'getConfigurationsWithStatus',
      'refreshConfigurations',
      'createConfiguration',
      'updateConfiguration'
    ]);
    configs.getSpecifications.and.returnValue(of([spec]));
    configs.getConfigurationsWithStatus.and.returnValue(polled);
    shared = jasmine.createSpyObj<SharedService>('SharedService', [
      'getFeatures',
      'getServiceConfiguration',
      'runOperation',
      'refreshMappings'
    ]);
    shared.getFeatures.and.resolveTo({ userHasMappingAdminRole: true } as never);
    shared.getServiceConfiguration.and.resolveTo({ logPayload: true } as never);
    alert = jasmine.createSpyObj<AlertService>('AlertService', ['add', 'success', 'danger']);
    drawers = jasmine.createSpyObj<BottomDrawerService>('BottomDrawerService', ['openDrawer']);
    cdr = jasmine.createSpyObj<ChangeDetectorRef>('ChangeDetectorRef', ['markForCheck']);
    TestBed.configureTestingModule({
      providers: [
        { provide: ConnectorLogService, useValue: logs },
        { provide: ConnectorConfigurationService, useValue: configs },
        { provide: SharedService, useValue: shared },
        { provide: AlertService, useValue: alert },
        { provide: BottomDrawerService, useValue: drawers },
        { provide: ChangeDetectorRef, useValue: cdr },
        { provide: ActivatedRoute, useValue: {} }
      ]
    });
  });

  describe('ngOnInit', () => {
    it('loads features, service configuration and the route connector, and starts the status log', async () => {
      const component = create();

      await component.ngOnInit();

      expect(component.feature).toEqual({ userHasMappingAdminRole: true } as never);
      expect(component.serviceConfiguration).toEqual({ logPayload: true } as never);
      expect(component.configuration.identifier).toBe('c1');
      expect(logs.startConnectorStatusLogs).toHaveBeenCalled();
      expect(component.statusLogs$).toBe(statusLogs);
      expect(component.filterStatusLog.connectorIdentifier).toBe('c1');
      expect(logs.updateStatusLogs).toHaveBeenCalledWith(component.filterStatusLog);
      expect(cdr.markForCheck).toHaveBeenCalled();
      component.ngOnDestroy();
    });

    it('re-filters the status log when the route switches to another connector', async () => {
      const component = create();
      await component.ngOnInit();
      logs.updateStatusLogs.calls.reset();

      routeData.next({ connector: connector('c2') });

      expect(component.configuration.identifier).toBe('c2');
      expect(component.filterStatusLog.connectorIdentifier).toBe('c2');
      expect(logs.updateStatusLogs).toHaveBeenCalledWith(
        jasmine.objectContaining({ connectorIdentifier: 'c2' })
      );
      component.ngOnDestroy();
    });

    it('keeps the configuration live from the polling stream, using the connector currently shown', async () => {
      const component = create();
      await component.ngOnInit();
      routeData.next({ connector: connector('c2') });

      // The first-opened connector must not overwrite the current one
      polled.next([{ ...connector('c1'), enabled: true }, { ...connector('c2'), enabled: true, status: 'CONNECTED' } as never]);

      expect(component.configuration.identifier).toBe('c2');
      expect(component.configuration.enabled).toBeTrue();
      component.ngOnDestroy();
    });

    it('ignores a poll result that does not contain the shown connector', async () => {
      const component = create();
      await component.ngOnInit();
      const shown = component.configuration;

      polled.next([connector('other')]);

      expect(component.configuration).toBe(shown);
      component.ngOnDestroy();
    });

    it('survives an error on the status log stream', async () => {
      spyOn(console, 'error');
      const component = create();
      await component.ngOnInit();

      statusLogs.error(new Error('socket'));

      expect(console.error).toHaveBeenCalledWith('Error receiving logs:', jasmine.any(Error));
      component.ngOnDestroy();
    });

    it('stops reacting to route and poll updates after destroy and stops the status log', async () => {
      const component = create();
      await component.ngOnInit();
      component.ngOnDestroy();
      const shown = component.configuration;

      routeData.next({ connector: connector('c9') });
      polled.next([connector('c1')]);

      expect(component.configuration).toBe(shown);
      expect(logs.stopConnectorStatusLogs).toHaveBeenCalled();
    });
  });

  describe('onConfigurationUpdate', () => {
    function drawerResolving(result: Promise<unknown>) {
      drawers.openDrawer.and.returnValue({ instance: { result } } as never);
    }

    it('opens the drawer in update mode for an admin on a disabled connector and saves the result', async () => {
      const component = create();
      await component.ngOnInit();
      const edited = { ...connector('c1'), name: 'renamed' };
      drawerResolving(Promise.resolve(edited));
      configs.updateConfiguration.and.resolveTo({ status: 200 } as never);

      await component.onConfigurationUpdate();

      const initialState = drawers.openDrawer.calls.mostRecent().args[1].initialState as Record<string, unknown>;
      expect(initialState['action']).toBe('update');
      expect(initialState['add']).toBeFalse();
      expect(initialState['specifications']).toEqual([spec]);
      expect(component.configuration.name).toBe('renamed');
      expect(configs.updateConfiguration).toHaveBeenCalledTimes(1);
      expect(alert.success).toHaveBeenCalledWith('Updated successfully.');
      expect(configs.refreshConfigurations).toHaveBeenCalled();
      component.ngOnDestroy();
    });

    it('opens the drawer read-only when the connector is enabled', async () => {
      routeData.next({ connector: connector('c1', true) });
      const component = create();
      await component.ngOnInit();
      drawerResolving(Promise.resolve(undefined));

      await component.onConfigurationUpdate();

      const initialState = drawers.openDrawer.calls.mostRecent().args[1].initialState as Record<string, unknown>;
      expect(initialState['action']).toBe('view');
      component.ngOnDestroy();
    });

    it('opens the drawer read-only for a non-admin', async () => {
      shared.getFeatures.and.resolveTo({ userHasMappingAdminRole: false } as never);
      const component = create();
      await component.ngOnInit();
      drawerResolving(Promise.resolve(undefined));

      await component.onConfigurationUpdate();

      const initialState = drawers.openDrawer.calls.mostRecent().args[1].initialState as Record<string, unknown>;
      expect(initialState['action']).toBe('view');
      component.ngOnDestroy();
    });

    it('does not save when the drawer is cancelled, but still refreshes', async () => {
      const component = create();
      await component.ngOnInit();
      drawerResolving(Promise.reject('cancel'));

      await component.onConfigurationUpdate();

      expect(configs.updateConfiguration).not.toHaveBeenCalled();
      expect(configs.createConfiguration).not.toHaveBeenCalled();
      expect(alert.success).not.toHaveBeenCalled();
      expect(configs.refreshConfigurations).toHaveBeenCalled();
      expect(component.configuration.identifier).toBe('c1');
      component.ngOnDestroy();
    });

    it('reports a failed update', async () => {
      const component = create();
      await component.ngOnInit();
      drawerResolving(Promise.resolve(connector('c1')));
      configs.updateConfiguration.and.resolveTo({ status: 500 } as never);

      await component.onConfigurationUpdate();

      expect(alert.danger).toHaveBeenCalledWith('Failed to update connector configuration');
      expect(alert.success).not.toHaveBeenCalled();
      component.ngOnDestroy();
    });
  });

  describe('onConfigurationToggle', () => {
    it('connects a disabled connector, flips enabled optimistically and refreshes both mapping directions', async () => {
      const component = create();
      await component.ngOnInit();
      shared.runOperation.and.resolveTo({ status: 201 } as never);

      await component.onConfigurationToggle();

      expect(shared.runOperation).toHaveBeenCalledWith({
        operation: 'CONNECT',
        parameter: { connectorIdentifier: 'c1' }
      } as never);
      expect(component.configuration.enabled).toBeTrue();
      expect(component.isTogglingConnection).toBeFalse();
      expect(configs.refreshConfigurations).toHaveBeenCalled();
      expect(shared.refreshMappings).toHaveBeenCalledWith(Direction.INBOUND);
      expect(shared.refreshMappings).toHaveBeenCalledWith(Direction.OUTBOUND);
      component.ngOnDestroy();
    });

    it('disconnects an enabled connector', async () => {
      routeData.next({ connector: connector('c1', true) });
      const component = create();
      await component.ngOnInit();
      shared.runOperation.and.resolveTo({ status: 201 } as never);

      await component.onConfigurationToggle();

      expect(shared.runOperation).toHaveBeenCalledWith({
        operation: 'DISCONNECT',
        parameter: { connectorIdentifier: 'c1' }
      } as never);
      expect(component.configuration.enabled).toBeFalse();
      component.ngOnDestroy();
    });

    it('leaves enabled untouched and alerts when the operation is not queued', async () => {
      const component = create();
      await component.ngOnInit();
      shared.runOperation.and.resolveTo({ status: 500 } as never);

      await component.onConfigurationToggle();

      expect(component.configuration.enabled).toBeFalse();
      expect(alert.danger).toHaveBeenCalledWith('Failed to establish connection!');
      expect(component.isTogglingConnection).toBeFalse();
      component.ngOnDestroy();
    });

    it('ignores a second click while the first is still running', async () => {
      const component = create();
      await component.ngOnInit();
      let release: (v: unknown) => void;
      shared.runOperation.and.returnValue(new Promise(resolve => (release = resolve)) as never);

      const first = component.onConfigurationToggle();
      await component.onConfigurationToggle();
      expect(shared.runOperation).toHaveBeenCalledTimes(1);
      expect(component.isTogglingConnection).toBeTrue();

      release({ status: 201 });
      await first;
      expect(component.isTogglingConnection).toBeFalse();
      component.ngOnDestroy();
    });

    it('releases the guard when the operation throws', async () => {
      const component = create();
      await component.ngOnInit();
      shared.runOperation.and.rejectWith(new Error('net'));

      await expectAsync(component.onConfigurationToggle()).toBeRejectedWithError('net');

      expect(component.isTogglingConnection).toBeFalse();
      component.ngOnDestroy();
    });
  });

  describe('helpers', () => {
    it('reloadData refreshes the configurations', () => {
      create().reloadData();
      expect(configs.refreshConfigurations).toHaveBeenCalled();
    });

    it('getSeverityClass defaults a missing severity to info', () => {
      const component = create();
      expect(component.getSeverityClass(undefined)).toBe(component.getSeverityClass('info'));
      expect(component.getSeverityClass(null)).toBe(component.getSeverityClass('info'));
    });
  });
});
