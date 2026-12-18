/*
 * Copyright (c) 2022-2026 Cumulocity GmbH.
 *
 * SPDX-License-Identifier: Apache-2.0
 */

import { NO_ERRORS_SCHEMA } from '@angular/core';
import { fakeAsync, flushMicrotasks, TestBed } from '@angular/core/testing';
import { AlertService, BottomDrawerRef } from '@c8y/ngx-components';
import { AssetSelectionChangeEvent } from '@c8y/ngx-components/assets-navigator';
import { InventoryService } from '@c8y/client';
import { of } from 'rxjs';
import { Direction } from '../../shared';
import { ConnectorConfigurationService } from '../../shared/service/connector-configuration.service';
import { ExplorerSessionSnapshot, ExplorerStartResult, MessageExplorerDrawerComponent } from './message-explorer-drawer.component';

describe('MessageExplorerDrawerComponent', () => {
  let drawerRef: jasmine.SpyObj<BottomDrawerRef<MessageExplorerDrawerComponent>>;
  let alert: jasmine.SpyObj<AlertService>;
  let inventory: jasmine.SpyObj<InventoryService>;
  let connectorConfig: jasmine.SpyObj<ConnectorConfigurationService>;

  const configs = [
    { identifier: 'in', name: 'Inbound only', connectorType: 'MQTT', enabled: true },
    { identifier: 'both', name: 'Both', connectorType: 'KAFKA', enabled: false },
    { identifier: 'out', name: 'Outbound only', connectorType: 'HTTP', enabled: true },
    { identifier: 'unknown', name: 'No spec', connectorType: 'X', enabled: true }
  ];
  const specs = [
    { connectorType: 'MQTT', supportedDirections: [Direction.INBOUND] },
    { connectorType: 'KAFKA', supportedDirections: [Direction.INBOUND, Direction.OUTBOUND] },
    { connectorType: 'HTTP', supportedDirections: [Direction.OUTBOUND] }
  ];

  function create(inputs: Partial<MessageExplorerDrawerComponent> = {}): MessageExplorerDrawerComponent {
    const c = TestBed.createComponent(MessageExplorerDrawerComponent).componentInstance;
    Object.assign(c, inputs);
    return c;
  }

  function detail(data: Record<string, unknown>): void {
    inventory.detail.and.resolveTo({ data } as never);
  }

  beforeEach(() => {
    drawerRef = jasmine.createSpyObj<BottomDrawerRef<MessageExplorerDrawerComponent>>('BottomDrawerRef', ['close']);
    alert = jasmine.createSpyObj<AlertService>('AlertService', ['warning']);
    inventory = jasmine.createSpyObj<InventoryService>('InventoryService', ['detail']);
    connectorConfig = jasmine.createSpyObj<ConnectorConfigurationService>('CCS', ['getConfigurations', 'getSpecifications']);
    connectorConfig.getConfigurations.and.returnValue(of(configs as never));
    connectorConfig.getSpecifications.and.returnValue(of(specs as never));
    TestBed.configureTestingModule({
      imports: [MessageExplorerDrawerComponent],
      providers: [
        { provide: BottomDrawerRef, useValue: drawerRef },
        { provide: AlertService, useValue: alert },
        { provide: InventoryService, useValue: inventory },
        { provide: ConnectorConfigurationService, useValue: connectorConfig }
      ]
    });
    TestBed.overrideComponent(MessageExplorerDrawerComponent, {
      set: { imports: [], schemas: [NO_ERRORS_SCHEMA], template: '<div></div>' }
    });
  });

  describe('connectors', () => {
    it('lists only connectors that support the inbound direction, and none without a spec', async () => {
      const c = create();

      await c.ngOnInit();

      expect(c.connectors.map(x => x.identifier)).toEqual(['in', 'both']);
    });

    it('filters to outbound-capable connectors when the direction changes', async () => {
      const c = create();
      await c.ngOnInit();
      c.selectedConnectorIdentifier = 'in';
      c.selectedDeviceList = [{ id: '1' } as never];
      c.deviceTypeFilter = 'x';
      c.outboundFilterMode = 'deviceType';

      c.direction = 'OUTBOUND';
      c.onDirectionChange();

      expect(c.connectors.map(x => x.identifier)).toEqual(['both', 'out']);
      expect(c.selectedConnectorIdentifier).toBe('');
      expect(c.selectedDeviceList).toEqual([]);
      expect(c.deviceTypeFilter).toBe('');
      expect(c.outboundFilterMode).toBe('source');
    });

    it('treats only an explicit enabled=false as disabled', () => {
      const c = create();

      expect(c.isConnectorDisabled({ enabled: false } as never)).toBeTrue();
      expect(c.isConnectorDisabled({ enabled: true } as never)).toBeFalse();
      expect(c.isConnectorDisabled({} as never)).toBeFalse();
    });

    it('stops listening to configuration changes when destroyed', async () => {
      const configs$ = new (await import('rxjs')).BehaviorSubject(configs as never);
      connectorConfig.getConfigurations.and.returnValue(configs$);
      const fixture = TestBed.createComponent(MessageExplorerDrawerComponent);
      await fixture.componentInstance.ngOnInit();

      fixture.destroy();
      configs$.next([] as never);

      expect(fixture.componentInstance.allConnectors.length).toBe(4);
    });
  });

  describe('edit mode', () => {
    const snapshot: ExplorerSessionSnapshot = {
      connectorIdentifier: 'both', topic: 'a/#', maxMessages: 12, sessionTTLMinutes: 4, direction: 'OUTBOUND'
    };

    it('is on exactly when a snapshot is given', () => {
      expect(create().editMode).toBeFalse();
      expect(create({ editSnapshot: snapshot }).editMode).toBeTrue();
    });

    it('pre-fills the form and re-selects the connector once the options exist', async () => {
      const c = create({ editSnapshot: snapshot });

      await c.ngOnInit();

      expect(c.direction).toBe('OUTBOUND');
      expect(c.topic).toBe('a/#');
      expect(c.maxMessages).toBe(12);
      expect(c.sessionTTLMinutes).toBe(4);
      expect(c.selectedConnectorIdentifier).toBe('both');
    });

    it('restores the source device using its stored name, then the inventory type', async () => {
      detail({ name: 'Fresh name', type: 'c8y_Thermo' });
      const c = create({ editSnapshot: { ...snapshot, sourceId: '5', deviceName: 'Old name' } });

      await c.ngOnInit();

      expect(inventory.detail).toHaveBeenCalledOnceWith('5');
      expect(c.selectedDeviceList).toEqual([{ id: '5', name: 'Fresh name', type: 'c8y_Thermo' } as never]);
      expect(c.selectedDeviceType).toBe('c8y_Thermo');
      expect(c.outboundFilterMode).toBe('source');
    });

    it('keeps the stored device name when the inventory lookup fails', async () => {
      inventory.detail.and.rejectWith(new Error('404'));
      const c = create({ editSnapshot: { ...snapshot, sourceId: '5', deviceName: 'Old name' } });

      await c.ngOnInit();

      expect(c.selectedDeviceList).toEqual([{ id: '5', name: 'Old name' } as never]);
      expect(c.selectedDeviceType).toBeNull();
    });

    it('opens in device-type mode when only a type filter was stored', async () => {
      const c = create({ editSnapshot: { ...snapshot, deviceTypeFilter: 'c8y_X' } });

      await c.ngOnInit();

      expect(c.outboundFilterMode).toBe('deviceType');
      expect(c.deviceTypeFilter).toBe('c8y_X');
      expect(inventory.detail).not.toHaveBeenCalled();
    });
  });

  describe('outbound filter mode', () => {
    it('clears the type filter when switching back to source mode', () => {
      const c = create();
      c.deviceTypeFilter = 'x';
      c.outboundFilterMode = 'source';

      c.onOutboundFilterModeChange();

      expect(c.deviceTypeFilter).toBe('');
    });

    it('clears the selected device when switching to type mode', () => {
      const c = create();
      c.selectedDeviceList = [{ id: '1' } as never];
      c.selectedDeviceType = 't';
      c.outboundFilterMode = 'deviceType';

      c.onOutboundFilterModeChange();

      expect(c.selectedDeviceList).toEqual([]);
      expect(c.selectedDeviceType).toBeNull();
    });
  });

  describe('selecting a device', () => {
    it('takes the type from a full managed object without a lookup', () => {
      const c = create();

      c.onDeviceSelected({ items: { id: '1', type: 'dt' } } as unknown as AssetSelectionChangeEvent);

      expect(c.selectedDeviceType).toBe('dt');
      expect(inventory.detail).not.toHaveBeenCalled();
    });

    it('wraps a single item in a list and looks the type up when it is missing', fakeAsync(() => {
      detail({ type: 'looked-up' });
      const c = create();

      c.onDeviceSelected({ items: { id: 9 } } as unknown as AssetSelectionChangeEvent);
      flushMicrotasks();

      expect(c.selectedDeviceList.length).toBe(1);
      expect(inventory.detail).toHaveBeenCalledOnceWith('9');
      expect(c.selectedDeviceType).toBe('looked-up');
    }));

    it('falls back to no type when the lookup fails', fakeAsync(() => {
      inventory.detail.and.rejectWith(new Error('x'));
      const c = create();
      c.selectedDeviceType = 'stale';

      c.onDeviceSelected({ items: [{ id: '1' }] } as unknown as AssetSelectionChangeEvent);
      flushMicrotasks();

      expect(c.selectedDeviceType).toBeNull();
    }));

    it('clears device and type when the selection is emptied', () => {
      const c = create();
      c.selectedDeviceType = 'dt';

      c.onDeviceSelected({ items: undefined } as unknown as AssetSelectionChangeEvent);

      expect(c.selectedDeviceList).toEqual([]);
      expect(c.selectedDeviceType).toBeNull();
    });
  });

  describe('onStart', () => {
    async function ready(inputs: Partial<MessageExplorerDrawerComponent> = {}): Promise<MessageExplorerDrawerComponent> {
      const c = create(inputs);
      await c.ngOnInit();
      return c;
    }

    it('requires a connector for inbound sessions', async () => {
      const c = await ready();
      c.topic = 'a/#';

      await c.onStart();

      expect(alert.warning).toHaveBeenCalledOnceWith('Please select a connector.');
      expect(drawerRef.close).not.toHaveBeenCalled();
    });

    it('requires a non-blank topic for inbound sessions', async () => {
      const c = await ready();
      c.selectedConnectorIdentifier = 'in';
      c.topic = '   ';

      await c.onStart();

      expect(alert.warning).toHaveBeenCalledOnceWith('Please enter a topic to listen on.');
    });

    it('requires a source in outbound source mode', async () => {
      const c = await ready();
      c.direction = 'OUTBOUND';

      await c.onStart();

      expect(alert.warning).toHaveBeenCalledOnceWith('Please select a device or group to monitor.');
    });

    it('requires a device type in outbound type mode', async () => {
      const c = await ready();
      c.direction = 'OUTBOUND';
      c.outboundFilterMode = 'deviceType';
      c.deviceTypeFilter = '  ';

      await c.onStart();

      expect(alert.warning).toHaveBeenCalledOnceWith('Please enter a device type to monitor.');
    });

    it('resolves an inbound request with the trimmed topic and the connector name', async () => {
      const c = await ready();
      c.selectedConnectorIdentifier = 'in';
      c.topic = '  sensors/+  ';
      const resultPromise: Promise<ExplorerStartResult | null> = c.result;

      await c.onStart();

      expect(await resultPromise).toEqual({
        connectorIdentifier: 'in', connectorName: 'Inbound only', topic: 'sensors/+', maxMessages: 50,
        sessionTTLMinutes: 10, direction: 'INBOUND', sourceId: undefined, deviceName: undefined,
        deviceType: null, deviceTypeFilter: undefined
      });
      expect(drawerRef.close).toHaveBeenCalledTimes(1);
    });

    it('falls back to the default limits for non-positive values and to the identifier for an unknown connector', async () => {
      const c = await ready();
      c.selectedConnectorIdentifier = 'ghost';
      c.topic = 't';
      c.maxMessages = 0;
      c.sessionTTLMinutes = -3;

      await c.onStart();
      const r = (await c.result)!;

      expect(r.maxMessages).toBe(50);
      expect(r.sessionTTLMinutes).toBe(10);
      expect(r.connectorName).toBe('ghost');
    });

    it('resolves an outbound source request with topic "#", the device and its awaited type', async () => {
      const c = await ready();
      c.direction = 'OUTBOUND';
      c.selectedConnectorIdentifier = 'out';
      c.topic = 'ignored';
      detail({ type: 'late-type' });
      c.onDeviceSelected({ items: { id: '3', name: 'Dev 3' } } as unknown as AssetSelectionChangeEvent);

      await c.onStart();
      const r = (await c.result)!;

      expect(r.topic).toBe('#');
      expect(r.sourceId).toBe('3');
      expect(r.deviceName).toBe('Dev 3');
      expect(r.deviceType).toBe('late-type');
      expect(r.deviceTypeFilter).toBeUndefined();
    });

    it('resolves an outbound type request with the trimmed filter and no source', async () => {
      const c = await ready();
      c.direction = 'OUTBOUND';
      c.selectedConnectorIdentifier = 'out';
      c.outboundFilterMode = 'deviceType';
      c.deviceTypeFilter = ' c8y_Fridge ';

      await c.onStart();
      const r = (await c.result)!;

      expect(r.deviceTypeFilter).toBe('c8y_Fridge');
      expect(r.sourceId).toBeUndefined();
      expect(r.deviceType).toBeNull();
    });
  });

  describe('onCancel', () => {
    it('resolves with null and closes the drawer', async () => {
      const c = create();

      c.onCancel();

      expect(await c.result).toBeNull();
      expect(drawerRef.close).toHaveBeenCalledTimes(1);
    });
  });
});
