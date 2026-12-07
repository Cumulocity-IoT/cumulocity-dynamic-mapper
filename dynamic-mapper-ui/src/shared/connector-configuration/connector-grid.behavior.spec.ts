/*
 * Copyright (c) 2022-2026 Cumulocity GmbH.
 *
 * SPDX-License-Identifier: Apache-2.0
 */

import { NO_ERRORS_SCHEMA } from '@angular/core';
import { ComponentFixture, fakeAsync, flushMicrotasks, TestBed } from '@angular/core/testing';
import { ActionControl, AlertService, BottomDrawerService, BuiltInActionType, DataGridComponent } from '@c8y/ngx-components';
import { BsModalService } from 'ngx-bootstrap/modal';
import { BehaviorSubject, of, Subject, throwError } from 'rxjs';
import { Direction, Feature } from '../mapping/mapping.model';
import { ConnectorConfigurationService } from '../service/connector-configuration.service';
import { SharedService } from '../service/shared.service';
import { ConnectorGridComponent } from './connector-grid.component';
import { ConnectorConfiguration, ConnectorSpecification, ConnectorType } from './connector.model';

function conf(over: Partial<ConnectorConfiguration> = {}): ConnectorConfiguration {
  return {
    identifier: 'id', name: 'N', connectorType: ConnectorType.MQTT, enabled: false,
    supportedDirections: [Direction.INBOUND], properties: { host: 'h' }, ...over
  } as ConnectorConfiguration;
}

describe('ConnectorGridComponent behavior', () => {
  let fixture: ComponentFixture<ConnectorGridComponent>;
  let svc: jasmine.SpyObj<ConnectorConfigurationService>;
  let alert: jasmine.SpyObj<AlertService>;
  let shared: jasmine.SpyObj<SharedService>;
  let modals: jasmine.SpyObj<BsModalService>;
  let drawers: jasmine.SpyObj<BottomDrawerService>;
  let configs$: BehaviorSubject<ConnectorConfiguration[]>;
  let specs: ConnectorSpecification[];
  let feature: Partial<Feature>;
  let countdown: { start: jasmine.Spy; stop: jasmine.Spy; reset: jasmine.Spy };

  function setup(inputs: Record<string, unknown> = {}): ConnectorGridComponent {
    fixture = TestBed.createComponent(ConnectorGridComponent);
    for (const [k, v] of Object.entries(inputs)) fixture.componentRef.setInput(k, v);
    const c = fixture.componentInstance;
    Object.assign(c, {
      countdownIntervalComponent: () => countdown,
      connectorGrid: () => jasmine.createSpyObj<DataGridComponent>('Grid', ['setItemsSelected', 'setAllItemsSelected'])
    });
    return c;
  }

  async function init(inputs: Record<string, unknown> = {}): Promise<ConnectorGridComponent> {
    const c = setup(inputs);
    await c.ngOnInit();
    return c;
  }

  function action(c: ConnectorGridComponent, type: string): ActionControl {
    return c.actionControls.find(a => a.type === type)!;
  }
  const visible = (c: ConnectorGridComponent, type: string, item: ConnectorConfiguration): boolean =>
    action(c, type)?.showIf?.(item as never) ?? false;

  beforeEach(() => {
    configs$ = new BehaviorSubject<ConnectorConfiguration[]>([]);
    specs = [];
    feature = { userHasMappingAdminRole: true, pulsarAvailable: false };
    svc = jasmine.createSpyObj<ConnectorConfigurationService>('CCS', [
      'getConfigurationsWithStatus', 'getSpecifications', 'getAvailablePollingIntervals',
      'getCurrentPollingIntervalValue', 'setPollingInterval', 'setPollingEnabled', 'refreshConfigurations',
      'createConfiguration', 'updateConfiguration', 'deleteConfiguration'
    ]);
    svc.getConfigurationsWithStatus.and.returnValue(configs$);
    svc.getSpecifications.and.callFake(() => of(specs));
    svc.getAvailablePollingIntervals.and.returnValue([{ label: '5s', value: 5000 }] as never);
    svc.getCurrentPollingIntervalValue.and.returnValue(5000);
    svc.createConfiguration.and.resolveTo({ status: 201 } as never);
    svc.updateConfiguration.and.resolveTo({ status: 200 } as never);
    svc.deleteConfiguration.and.resolveTo({ status: 204 } as never);
    alert = jasmine.createSpyObj<AlertService>('AlertService', ['success', 'warning', 'danger']);
    shared = jasmine.createSpyObj<SharedService>('SharedService', ['getFeatures']);
    shared.getFeatures.and.callFake(() => Promise.resolve(feature as Feature));
    modals = jasmine.createSpyObj<BsModalService>('BsModalService', ['show']);
    drawers = jasmine.createSpyObj<BottomDrawerService>('BottomDrawerService', ['openDrawer']);
    countdown = jasmine.createSpyObj('Countdown', ['start', 'stop', 'reset']);

    TestBed.configureTestingModule({
      imports: [ConnectorGridComponent],
      providers: [
        { provide: ConnectorConfigurationService, useValue: svc },
        { provide: AlertService, useValue: alert },
        { provide: SharedService, useValue: shared },
        { provide: BsModalService, useValue: modals },
        { provide: BottomDrawerService, useValue: drawers }
      ]
    });
    // CoreModule cannot be created in TestBed (NG0201); only the class is exercised.
    TestBed.overrideComponent(ConnectorGridComponent, {
      set: { imports: [], providers: [], schemas: [NO_ERRORS_SCHEMA], template: '<div></div>' }
    });
  });

  describe('rows', () => {
    async function rows(c: ConnectorGridComponent): Promise<ConnectorConfiguration[]> {
      let latest: ConnectorConfiguration[] = [];
      c.configurations$.subscribe(r => latest = r);
      return latest;
    }

    it('shows connectors sorted by name, with an id, and hides the internal TEST connector', async () => {
      configs$.next([
        conf({ identifier: 'b', name: 'beta' }),
        conf({ identifier: 't', name: 'aa', connectorType: ConnectorType.TEST }),
        conf({ identifier: 'a', name: 'Alpha' })
      ]);
      const c = await init();

      const result = await rows(c);

      expect(result.map(r => [r.name, (r as unknown as { id: string }).id])).toEqual([['Alpha', 'a'], ['beta', 'b']]);
      expect(c.loading).toBeFalse();
    });

    it('only shows connectors that support one of the host directions', async () => {
      configs$.next([
        conf({ identifier: 'i', name: 'in', supportedDirections: [Direction.INBOUND] }),
        conf({ identifier: 'o', name: 'out', supportedDirections: [Direction.OUTBOUND] }),
        conf({ identifier: 'n', name: 'none', supportedDirections: undefined })
      ]);
      const c = await init({ directions: [Direction.OUTBOUND] });
      TestBed.tick();

      expect((await rows(c)).map(r => r.identifier)).toEqual(['o']);
    });

    it('narrows to the direction the user picked in the filter', async () => {
      configs$.next([
        conf({ identifier: 'i', name: 'in', supportedDirections: [Direction.INBOUND] }),
        conf({ identifier: 'b', name: 'both', supportedDirections: [Direction.INBOUND, Direction.OUTBOUND] }),
        conf({ identifier: 'o', name: 'out', supportedDirections: [Direction.OUTBOUND] })
      ]);
      const c = await init();
      const seen: string[][] = [];
      c.configurations$.subscribe(r => seen.push(r.map(x => x.identifier)));

      c.onDirectionFilterChange(Direction.OUTBOUND);
      c.onDirectionFilterChange('ALL');

      expect(seen).toEqual([['b', 'i', 'o'], ['b', 'o'], ['b', 'i', 'o']]);
    });

    it('stops showing the loading state when the connectors cannot be loaded', async () => {
      svc.getConfigurationsWithStatus.and.returnValue(throwError(() => new Error('down')));
      const c = await init();

      expect(c.loading).toBeFalse();
    });

    it('looks up names by identifier', async () => {
      configs$.next([conf({ identifier: 'a', name: 'Alpha' })]);
      const c = await init();

      expect(c.findNameByIdent('a')).toBe('Alpha');
      expect(c.findNameByIdent('zzz')).toBeUndefined();
    });
  });

  describe('selection and deployment entry', () => {
    it('starts with the connectors of the deployment entry and reports a changed selection', async () => {
      configs$.next([conf({ identifier: 'a', name: 'A' }), conf({ identifier: 'b', name: 'B' })]);
      const entry = { identifier: 'm', connectors: ['a'] };
      const c = await init({ selectable: true, deploymentMapEntry: entry });
      const emitted: unknown[] = [];
      c.deploymentMapEntryChange.subscribe(e => emitted.push(e));

      expect(c.selected).toEqual(['a']);
      expect(emitted).toEqual([]);

      c.onSelectionChanged(['a', 'b']);

      expect(emitted).toEqual([{ identifier: 'm', connectors: ['a', 'b'] }]);
    });

    it('does not report anything for an unchanged selection', async () => {
      configs$.next([conf({ identifier: 'a', name: 'A' })]);
      const c = await init({ selectable: true, deploymentMapEntry: { identifier: 'm', connectors: ['a'] } });
      const emitted: unknown[] = [];
      c.deploymentMapEntryChange.subscribe(e => emitted.push(e));

      c.onSelectionChanged(['a']);
      configs$.next([conf({ identifier: 'a', name: 'A2' })]);

      expect(emitted).toEqual([]);
    });

    it('marks configurations as checked and read-only in read-only mode', async () => {
      configs$.next([conf({ identifier: 'a', name: 'A' }), conf({ identifier: 'b', name: 'B' })]);
      const c = await init({ selectable: true, readOnly: true, deploymentMapEntry: { identifier: 'm', connectors: ['b'] } });

      expect(c.configurations.map(x => [x.identifier, x['checked'], x['readOnly']])).toEqual([
        ['a', false, true], ['b', true, true]
      ]);
    });

    it('does not report a selection to the host in the non-selectable list', async () => {
      configs$.next([conf()]);
      const c = await init({ selectable: false, deploymentMapEntry: { identifier: 'm', connectors: [] } });
      const emitted: unknown[] = [];
      c.deploymentMapEntryChange.subscribe(e => emitted.push(e));

      c.onSelectionChanged(['id']);

      expect(emitted).toEqual([]);
    });
  });

  describe('columns', () => {
    it('drops the enabled column and the name renderer when selectable', async () => {
      const c = await init({ selectable: true });

      expect(c.columns.map(x => x.name)).not.toContain('enabled');
      expect(c.columns.find(x => x.name === 'name')!.cellRendererComponent).toBeUndefined();
    });

    it('keeps the enabled column and widens the status column by 4 points in the main list', async () => {
      const selectable = await init({ selectable: true });
      const selectableStatus = parseInt(selectable.columns.find(x => x.name === 'status')!.gridTrackSize as string);
      const c = await init({ selectable: false });

      expect(c.columns.map(x => x.name)).toContain('enabled');
      expect(c.columns.find(x => x.name === 'name')!.cellRendererComponent).toBeDefined();
      expect(c.columns.find(x => x.name === 'status')!.gridTrackSize).toBe(`${selectableStatus + 4}%`);
    });

    it('hides search always and bulk actions in read-only mode', async () => {
      expect((await init({ readOnly: false })).customClasses).toBe('hide-search');
      expect((await init({ readOnly: true })).customClasses).toBe('hide-search hide-bulk-actions');
    });
  });

  describe('action visibility', () => {
    it('offers only VIEW in the selectable picker, and VIEW ignores the role there', async () => {
      feature.userHasMappingAdminRole = false;
      const c = await init({ selectable: true });

      expect(c.actionControls.map(a => a.type)).toEqual(['VIEW']);
      expect(visible(c, 'VIEW', conf({ enabled: false }))).toBeTrue();
      expect(visible(c, 'VIEW', conf({ connectorType: ConnectorType.HTTP }))).toBeFalse();
    });

    it('lets admins edit, duplicate and delete only disabled connectors', async () => {
      const c = await init({ selectable: false });
      const off = conf({ enabled: false });
      const on = conf({ enabled: true });

      for (const type of [BuiltInActionType.Edit, 'duplicate', BuiltInActionType.Delete]) {
        expect(visible(c, type, off)).withContext(`${type} disabled`).toBeTrue();
        expect(visible(c, type, on)).withContext(`${type} enabled`).toBeFalse();
      }
    });

    it('shows VIEW to admins only for enabled connectors, and to non-admins always', async () => {
      const admin = await init({ selectable: false });
      expect(visible(admin, 'VIEW', conf({ enabled: true }))).toBeTrue();
      expect(visible(admin, 'VIEW', conf({ enabled: false }))).toBeFalse();

      feature.userHasMappingAdminRole = false;
      const viewer = await init({ selectable: false });
      expect(visible(viewer, 'VIEW', conf({ enabled: false }))).toBeTrue();
      expect(visible(viewer, 'VIEW', conf({ enabled: true }))).toBeTrue();
      expect(visible(viewer, BuiltInActionType.Edit, conf({ enabled: false }))).toBeFalse();
      expect(visible(viewer, BuiltInActionType.Delete, conf({ enabled: false }))).toBeFalse();
    });

    it('hides everything for a read-only grid and never offers actions on the default HTTP connector', async () => {
      const ro = await init({ selectable: false, readOnly: true });
      for (const a of ro.actionControls) {
        expect(visible(ro, a.type as string, conf({ enabled: false }))).withContext(String(a.type)).toBeFalse();
      }

      const c = await init({ selectable: false });
      const http = conf({ connectorType: ConnectorType.HTTP, enabled: false });
      for (const type of ['VIEW', 'duplicate', BuiltInActionType.Delete, 'EXPORT']) {
        expect(visible(c, type, http)).withContext(type).toBeFalse();
      }
      expect(visible(c, 'EXPORT', conf({ enabled: true }))).toBeTrue();
    });

    it('offers bulk export only in the main list', async () => {
      expect((await init({ selectable: true })).bulkActionControls).toEqual([]);
      expect((await init({ selectable: false })).bulkActionControls.map(b => b.type)).toEqual(['EXPORT']);
    });
  });

  describe('drawer flows', () => {
    function drawerResult(result: Promise<ConnectorConfiguration | undefined>): void {
      drawers.openDrawer.and.returnValue({ instance: { result } } as never);
    }

    beforeEach(() => {
      specs = [
        { connectorType: ConnectorType.MQTT, singleton: false },
        { connectorType: ConnectorType.CUMULOCITY_MQTT_SERVICE, singleton: true },
        { connectorType: ConnectorType.CUMULOCITY_MQTT_SERVICE_PULSAR, singleton: false },
        { connectorType: ConnectorType.TEST, singleton: false }
      ] as ConnectorSpecification[];
    });

    it('creates a connector from the add drawer and refreshes the list', async () => {
      const c = await init();
      drawerResult(Promise.resolve(conf({ identifier: 'new', name: 'New', enabled: true })));

      await c.onConfigurationAddOrUpdate(undefined as never);

      const state = drawers.openDrawer.calls.mostRecent().args[1]!.initialState as Record<string, unknown>;
      expect(state['action']).toBe('create');
      expect(svc.createConfiguration).toHaveBeenCalledOnceWith({
        identifier: 'new', connectorType: ConnectorType.MQTT, enabled: true, name: 'New', properties: { host: 'h' }
      } as never);
      expect(alert.success).toHaveBeenCalledOnceWith('Added successfully.');
      expect(svc.refreshConfigurations).toHaveBeenCalledTimes(1);
    });

    it('offers neither TEST nor an existing singleton, nor Pulsar when the feature is off', async () => {
      configs$.next([conf({ identifier: 's', name: 's', connectorType: ConnectorType.CUMULOCITY_MQTT_SERVICE })]);
      const c = await init();
      drawerResult(Promise.resolve(undefined));

      await c.onConfigurationAddOrUpdate(undefined as never);

      expect((drawers.openDrawer.calls.mostRecent().args[1]!.initialState as Record<string, unknown>)['allowedConnectors'])
        .toEqual([ConnectorType.MQTT]);
    });

    it('offers Pulsar when the feature is on, and a singleton that is not configured yet', async () => {
      feature.pulsarAvailable = true;
      const c = await init();
      drawerResult(Promise.resolve(undefined));

      await c.onConfigurationAddOrUpdate(undefined as never);

      expect((drawers.openDrawer.calls.mostRecent().args[1]!.initialState as Record<string, unknown>)['allowedConnectors'])
        .toEqual([ConnectorType.MQTT, ConnectorType.CUMULOCITY_MQTT_SERVICE, ConnectorType.CUMULOCITY_MQTT_SERVICE_PULSAR]);
    });

    it('opens a disabled connector for update and saves it', async () => {
      const c = await init({ selectable: false });
      const original = conf({ identifier: 'x', enabled: false });
      drawerResult(Promise.resolve(conf({ identifier: 'x', name: 'Renamed' })));

      await c.onConfigurationAddOrUpdate(original);

      const state = drawers.openDrawer.calls.mostRecent().args[1]!.initialState as Record<string, unknown>;
      expect(state['action']).toBe('update');
      expect(state['configuration']).not.toBe(original);
      expect(state['configuration']).toEqual(original);
      expect(svc.updateConfiguration).toHaveBeenCalledTimes(1);
      expect(alert.success).toHaveBeenCalledOnceWith('Updated successfully.');
    });

    it('opens an enabled connector, or any connector in the picker, read-only without saving', async () => {
      const c = await init({ selectable: false });
      drawerResult(Promise.resolve(conf({ enabled: true })));
      await c.onConfigurationAddOrUpdate(conf({ enabled: true }));
      expect((drawers.openDrawer.calls.mostRecent().args[1]!.initialState as Record<string, unknown>)['action']).toBe('view');

      const picker = await init({ selectable: true });
      drawerResult(Promise.resolve(conf({ enabled: false })));
      await picker.onConfigurationAddOrUpdate(conf({ enabled: false }));
      expect((drawers.openDrawer.calls.mostRecent().args[1]!.initialState as Record<string, unknown>)['action']).toBe('view');

      expect(svc.updateConfiguration).not.toHaveBeenCalled();
      expect(svc.createConfiguration).not.toHaveBeenCalled();
    });

    it('reports a failed save as an error', async () => {
      svc.createConfiguration.and.resolveTo({ status: 500 } as never);
      const c = await init();
      drawerResult(Promise.resolve(conf()));

      await c.onConfigurationAddOrUpdate(undefined as never);

      expect(alert.danger).toHaveBeenCalledOnceWith('Failed to create connector configuration');
      expect(alert.success).not.toHaveBeenCalled();
    });

    it('treats a dismissed drawer as cancel: no save, but the list is refreshed', async () => {
      const c = await init();
      drawerResult(Promise.reject(new Error('dismissed')));

      await c.onConfigurationAddOrUpdate(undefined as never);

      expect(svc.createConfiguration).not.toHaveBeenCalled();
      expect(svc.refreshConfigurations).toHaveBeenCalledTimes(1);
    });

    it('duplicates with a fresh identifier and "_copy" name, warns, and creates it', async () => {
      const c = await init();
      const source = conf({ identifier: 'orig', name: 'Broker' });
      drawers.openDrawer.and.callFake(((_cmp: unknown, opts: { initialState: { configuration: ConnectorConfiguration } }) => ({
        instance: { result: Promise.resolve(opts.initialState.configuration) }
      })) as never);

      await c.onConfigurationCopy(source);

      const created = svc.createConfiguration.calls.mostRecent().args[0] as unknown as ConnectorConfiguration;
      expect(created.name).toBe('Broker_copy');
      expect(created.identifier).not.toBe('orig');
      expect(source.name).toBe('Broker');
      expect(source.identifier).toBe('orig');
      expect(alert.warning).toHaveBeenCalledTimes(1);
      expect(alert.success).toHaveBeenCalledOnceWith('Added successfully.');
    });
  });

  describe('delete', () => {
    function confirmModal(): { closeSubject: Subject<boolean>; hide: jasmine.Spy } {
      const closeSubject = new Subject<boolean>();
      const hide = jasmine.createSpy('hide');
      modals.show.and.returnValue({ content: { closeSubject }, hide } as never);
      return { closeSubject, hide };
    }

    it('deletes by identifier after confirmation and closes the modal', fakeAsync(() => {
      const { closeSubject, hide } = confirmModal();
      const c = setup();

      c.onConfigurationDelete(conf({ identifier: 'gone' }));
      closeSubject.next(true);
      flushMicrotasks();

      expect(svc.deleteConfiguration).toHaveBeenCalledOnceWith('gone');
      expect(alert.success).toHaveBeenCalledOnceWith('Deleted successfully.');
      expect(hide).toHaveBeenCalledTimes(1);
    }));

    it('keeps the connector when the user declines, and still closes the modal', fakeAsync(() => {
      const { closeSubject, hide } = confirmModal();
      const c = setup();

      c.onConfigurationDelete(conf());
      closeSubject.next(false);
      flushMicrotasks();

      expect(svc.deleteConfiguration).not.toHaveBeenCalled();
      expect(hide).toHaveBeenCalledTimes(1);
    }));
  });

  describe('import and refresh', () => {
    it('refreshes after a successful import only, and always closes the dialog', async () => {
      const c = await init();
      const closeSubject = new Subject<boolean>();
      const hide = jasmine.createSpy('hide');
      modals.show.and.returnValue({ content: { closeSubject }, hide } as never);

      await c.onImport();
      closeSubject.next(false);
      expect(svc.refreshConfigurations).not.toHaveBeenCalled();
      closeSubject.next(true);

      expect(svc.refreshConfigurations).toHaveBeenCalledTimes(1);
      expect(hide).toHaveBeenCalledTimes(2);
    });

    it('refresh() asks the service to reload', async () => {
      (await init()).refresh();

      expect(svc.refreshConfigurations).toHaveBeenCalledTimes(1);
    });
  });

  describe('export', () => {
    let exported: unknown[][];

    async function exporting(): Promise<ConnectorGridComponent> {
      configs$.next([
        conf({ identifier: 'a', name: 'A', status: 'x' } as never),
        conf({ identifier: 'h', name: 'H', connectorType: ConnectorType.HTTP }),
        conf({ identifier: 'b', name: 'B' })
      ]);
      const c = await init();
      exported = [];
      spyOn(c as unknown as { exportConfigurations(x: unknown[]): void }, 'exportConfigurations')
        .and.callFake((x: unknown[]) => { exported.push(x); });
      return c;
    }

    it('exports all connectors except the default HTTP one, without runtime fields', async () => {
      const c = await exporting();

      await c.onExportAll();

      expect(exported).toEqual([[
        { identifier: 'a', connectorType: ConnectorType.MQTT, enabled: false, name: 'A', properties: { host: 'h' } },
        { identifier: 'b', connectorType: ConnectorType.MQTT, enabled: false, name: 'B', properties: { host: 'h' } }
      ]]);
    });

    it('exports a single connector', async () => {
      const c = await exporting();

      await c.exportSingle(conf({ identifier: 'one', name: 'One' }));

      expect((exported[0][0] as { identifier: string }).identifier).toBe('one');
      expect(exported[0].length).toBe(1);
    });

    it('exports only the selected connectors, skips HTTP, and clears the grid selection', async () => {
      const c = await exporting();
      const grid = jasmine.createSpyObj<DataGridComponent>('Grid', ['setAllItemsSelected']);
      Object.assign(c, { connectorGrid: () => grid });

      c.exportConnectorBulk(['b', 'h']);

      expect((exported[0] as { identifier: string }[]).map(x => x.identifier)).toEqual(['b']);
      expect(grid.setAllItemsSelected).toHaveBeenCalledOnceWith(false);
    });
  });

  describe('polling', () => {
    it('starts the countdown and enables polling by default', async () => {
      const c = await init();
      c.currentPollingInterval = 7000;
      let countdownValue = -1;
      c.nextTriggerCountdown$.subscribe(v => countdownValue = v);

      c.startCountdown();

      expect(countdownValue).toBe(7000);
      expect(countdown.start).toHaveBeenCalledTimes(1);
      expect(svc.setPollingEnabled).toHaveBeenCalledOnceWith(true);
    });

    it('turns the countdown and polling off and on with the auto-refresh checkbox', async () => {
      const c = await init();

      c.trackUserClickOnIntervalToggle({ target: { checked: false } } as unknown as Event);
      expect(countdown.stop).toHaveBeenCalledTimes(1);
      expect(svc.setPollingEnabled).toHaveBeenCalledWith(false);

      svc.setPollingEnabled.calls.reset();
      c.startCountdown();
      expect(countdown.start).not.toHaveBeenCalled();
      expect(svc.setPollingEnabled).not.toHaveBeenCalled();

      c.trackUserClickOnIntervalToggle({ target: { checked: true } } as unknown as Event);
      expect(countdown.start).toHaveBeenCalledTimes(1);
      expect(svc.setPollingEnabled).toHaveBeenCalledWith(true);
    });

    it('resets the countdown when it ends', async () => {
      const c = await init();

      c.onCountdownEnded();

      expect(countdown.reset).toHaveBeenCalledTimes(1);
    });

    it('stores a changed refresh interval and ignores a cleared one', async () => {
      const c = await init();

      c.toggleIntervalForm.get('refreshInterval')!.setValue(15000);
      c.toggleIntervalForm.get('refreshInterval')!.setValue(null);

      expect(svc.setPollingInterval).toHaveBeenCalledOnceWith(15000);
      expect(c.currentPollingInterval).toBe(15000);
    });

    it('pauses polling while the tab is hidden and resumes when visible again', async () => {
      const c = await init();
      c.ngAfterViewInit();
      const visibility = spyOnProperty(document, 'visibilityState', 'get');

      visibility.and.returnValue('hidden');
      document.dispatchEvent(new Event('visibilitychange'));
      expect(countdown.stop).toHaveBeenCalledTimes(1);
      expect(svc.setPollingEnabled).toHaveBeenCalledWith(false);

      countdown.start.calls.reset();
      visibility.and.returnValue('visible');
      document.dispatchEvent(new Event('visibilitychange'));
      expect(countdown.start).toHaveBeenCalledTimes(1);

      c.ngOnDestroy();
    });

    it('stops polling and ignores the tab once destroyed', async () => {
      const c = await init();
      c.ngAfterViewInit();

      c.ngOnDestroy();
      countdown.stop.calls.reset();
      document.dispatchEvent(new Event('visibilitychange'));

      expect(countdown.stop).not.toHaveBeenCalled();
      expect(svc.setPollingEnabled).toHaveBeenCalledWith(false);
    });
  });

  it('exposes the polling intervals from the service', async () => {
    const c = await init();

    expect(c.intervals).toEqual([{ label: '5s', value: 5000 }] as never);
    expect(c.currentPollingInterval).toBe(5000);
    expect(c.feature).toEqual(feature as Feature);
  });
});
