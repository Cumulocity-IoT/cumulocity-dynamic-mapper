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

import { TestBed } from '@angular/core/testing';
import { ActivatedRoute, Router } from '@angular/router';
import { AlertService, DatePipe, PopoverConfirmButtons, PopoverConfirmComponent } from '@c8y/ngx-components';
import { TranslateService } from '@ngx-translate/core';
import { BehaviorSubject, firstValueFrom, Subject, throwError } from 'rxjs';
import '../../shared';
import {
  Direction,
  MAPPING_STATUS_UNSPECIFIED,
  MAPPING_STATUS_UNSPECIFIED_LABEL,
  MappingStatus,
  Operation,
  SharedService
} from '../../shared';
import { MonitoringService } from '../shared/monitoring.service';
import { MonitoringComponent } from './monitoring.component';

type Row = MappingStatus & {
  healthDisplay: string;
  errorRateDisplay: string;
  requestsDisplay: string;
  processingTimeDisplay: string;
  lastMessageDisplay: string;
  lastErrorDisplay: string;
};

const status = (extra: Partial<MappingStatus>): MappingStatus =>
  ({ identifier: 'id', name: 'n', direction: Direction.INBOUND, ...extra }) as MappingStatus;

describe('MonitoringComponent', () => {
  let monitoring: jasmine.SpyObj<MonitoringService>;
  let shared: jasmine.SpyObj<SharedService>;
  let alert: jasmine.SpyObj<AlertService>;
  let statuses$: Subject<MappingStatus[]>;
  let router: { url: string };
  let datePipe: jasmine.SpyObj<DatePipe>;

  function create(): MonitoringComponent {
    return TestBed.runInInjectionContext(() => new MonitoringComponent());
  }

  async function init(url: string): Promise<MonitoringComponent> {
    router.url = url;
    const component = create();
    await component.ngOnInit();
    return component;
  }

  const rows = (c: MonitoringComponent) => firstValueFrom(c.mappingStatus$) as Promise<Row[]>;

  beforeEach(() => {
    statuses$ = new Subject();
    monitoring = jasmine.createSpyObj<MonitoringService>('MonitoringService', [
      'startMonitoring',
      'stopMonitoring',
      'getMappingStatus'
    ]);
    monitoring.startMonitoring.and.resolveTo();
    monitoring.getMappingStatus.and.returnValue(statuses$);
    shared = jasmine.createSpyObj<SharedService>('SharedService', ['runOperation']);
    shared.runOperation.and.resolveTo({ status: 200 } as never);
    alert = jasmine.createSpyObj<AlertService>('AlertService', ['success', 'danger']);
    datePipe = jasmine.createSpyObj<DatePipe>('DatePipe', ['transform']);
    datePipe.transform.and.callFake(((ms: number) => `T${ms}`) as never);
    router = { url: '/monitoring/statistic/inbound' };
    spyOn(console, 'error');
    TestBed.configureTestingModule({
      providers: [
        { provide: Router, useValue: router },
        { provide: TranslateService, useValue: { instant: (k: string) => k } },
        { provide: DatePipe, useValue: datePipe },
        { provide: MonitoringService, useValue: monitoring },
        { provide: AlertService, useValue: alert },
        { provide: SharedService, useValue: shared },
        { provide: ActivatedRoute, useValue: { snapshot: { data: { feature: { userHasMappingAdminRole: true } } } } }
      ]
    });
  });

  describe('initialization', () => {
    it('detects the inbound tab, shows the mapping topic and hides the publish topic', async () => {
      const component = await init('/monitoring/statistic/inbound');

      expect(component.direction).toBe(Direction.INBOUND);
      expect(component.titleStatistic).toBe('Statistic inbound');
      const names = component.columns.map(c => c.name);
      expect(names).toContain('mappingTopic');
      expect(names).not.toContain('publishTopic');
      expect(component.feature).toEqual({ userHasMappingAdminRole: true } as never);
      expect(monitoring.startMonitoring).toHaveBeenCalled();
      component.ngOnDestroy();
    });

    it('treats every other URL as outbound, with the publish topic instead', async () => {
      const component = await init('/monitoring/statistic/outbound');

      expect(component.direction).toBe(Direction.OUTBOUND);
      expect(component.titleStatistic).toBe('Statistic outbound');
      const names = component.columns.map(c => c.name);
      expect(names).toContain('publishTopic');
      expect(names).not.toContain('mappingTopic');
      component.ngOnDestroy();
    });

    it('ends loading after a successful start', async () => {
      const component = await init('/monitoring/statistic/inbound');
      const state = component.state$.value;
      expect(state.isLoading).toBeFalse();
      expect(state.error).toBeNull();
      component.ngOnDestroy();
    });

    it('reports a failed start of the monitoring service', async () => {
      monitoring.startMonitoring.and.rejectWith(new Error('no socket'));

      const component = await init('/monitoring/statistic/inbound');

      expect(component.state$.value.error).toBe('no socket');
      expect(component.state$.value.isLoading).toBeFalse();
      expect(alert.danger).toHaveBeenCalledWith('Failed to initialize monitoring');
      component.ngOnDestroy();
    });

    it('uses a translated text for errors that are not Error objects', async () => {
      monitoring.startMonitoring.and.rejectWith('weird');
      const component = await init('/monitoring/statistic/inbound');
      expect(component.state$.value.error).toBe('Unknown error occurred');
      component.ngOnDestroy();
    });

    it('survives an error in the status stream and alerts the user', async () => {
      monitoring.getMappingStatus.and.returnValue(throwError(() => new Error('stream broke')));

      const component = await init('/monitoring/statistic/inbound');

      // BUG: handleError() stores the message, but the fallback `of([])` then emits into the subscriber,
      // whose updateState({ error: null }) wipes it, so the inline error never shows; only the toast does.
      expect(component.state$.value.error).toBeNull();
      expect(alert.danger).toHaveBeenCalledWith('Failed to get mapping status');
      expect(console.error).toHaveBeenCalledWith('Failed to get mapping status', jasmine.any(Error));
      expect(await rows(component)).toEqual([]);
      component.ngOnDestroy();
    });

    it('stops monitoring and ignores later statuses after destroy', async () => {
      const component = await init('/monitoring/statistic/inbound');
      component.ngOnDestroy();

      statuses$.next([status({ name: 'late' })]);

      expect(monitoring.stopMonitoring).toHaveBeenCalled();
      expect(component.state$.value.mappingStatuses).toEqual([]);
    });
  });

  describe('rows', () => {
    it('keeps rows of the tab direction plus the direction-less catch-all, with it last', async () => {
      const component = await init('/monitoring/statistic/inbound');

      statuses$.next([
        status({ identifier: MAPPING_STATUS_UNSPECIFIED, name: 'ignored', direction: null }),
        status({ identifier: 'b', name: 'beta' }),
        status({ identifier: 'o', name: 'outbound one', direction: Direction.OUTBOUND }),
        status({ identifier: 'a', name: 'Alpha' })
      ]);

      const result = await rows(component);
      expect(result.map(r => r.name)).toEqual(['Alpha', 'beta', 'ignored']);
      expect(result[2].identifier).toBe(MAPPING_STATUS_UNSPECIFIED);
      component.ngOnDestroy();
    });

    it('sorts the catch-all by its label, not its stored name, when comparing equal-rank rows', async () => {
      const component = await init('/monitoring/statistic/inbound');
      statuses$.next([status({ identifier: 'z', name: MAPPING_STATUS_UNSPECIFIED_LABEL + 'x' }), status({ identifier: 'a', name: undefined })]);
      const result = await rows(component);
      expect(result.map(r => r.identifier)).toEqual(['a', 'z']);
      component.ngOnDestroy();
    });

    it('derives health from the failure streak, then from received messages', async () => {
      const component = await init('/monitoring/statistic/inbound');
      statuses$.next([
        status({ name: 'a', currentFailureCount: 3, messagesReceived: 100 }),
        status({ name: 'b', messagesReceived: 5 }),
        status({ name: 'c' })
      ]);
      const result = await rows(component);
      expect(result.map(r => r.healthDisplay)).toEqual(['Failing (3 in a row)', 'OK', 'Idle']);
      component.ngOnDestroy();
    });

    it('formats the error rate: blank without traffic, one decimal under 10 percent, capped at 100', async () => {
      const component = await init('/monitoring/statistic/inbound');
      statuses$.next([
        status({ name: 'a', messagesReceived: 0, errors: 4 }),
        status({ name: 'b', messagesReceived: 200, errors: 5 }),
        status({ name: 'c', messagesReceived: 100, errors: 25 }),
        status({ name: 'd', messagesReceived: 10, errors: 40 }),
        status({ name: 'e', messagesReceived: 100, errors: 0 })
      ]);
      const result = await rows(component);
      expect(result.map(r => r.errorRateDisplay)).toEqual(['', '2.5%', '25%', '100%', '0%']);
      component.ngOnDestroy();
    });

    it('formats requests and processing time only when messages were timed', async () => {
      const component = await init('/monitoring/statistic/inbound');
      statuses$.next([
        status({ name: 'a', timedMessages: 4, requestsCreated: 9, requestsFailed: 2, processingTimeTotalMs: 100, processingTimeMaxMs: 60 }),
        status({ name: 'b', timedMessages: 0, requestsCreated: 9 }),
        status({ name: 'c', timedMessages: 2 })
      ]);
      const result = await rows(component);
      expect(result.map(r => r.requestsDisplay)).toEqual(['9 (2)', '', '0 (0)']);
      expect(result.map(r => r.processingTimeDisplay)).toEqual(['25 / 60 ms', '', '0 / 0 ms']);
      component.ngOnDestroy();
    });

    it('formats timestamps through the date pipe and leaves "never" (0 or absent) empty', async () => {
      const component = await init('/monitoring/statistic/inbound');
      statuses$.next([
        status({ name: 'a', lastMessageAt: 1000, lastError: 'boom', lastErrorAt: 2000 }),
        status({ name: 'b', lastMessageAt: 0, lastError: 'no time' }),
        status({ name: 'c' })
      ]);
      const result = await rows(component);
      expect(result.map(r => r.lastMessageDisplay)).toEqual(['T1000', '', '']);
      expect(result.map(r => r.lastErrorDisplay)).toEqual(['T2000 - boom', ' - no time', '']);
      expect(datePipe.transform).toHaveBeenCalledWith(1000, 'medium');
      component.ngOnDestroy();
    });

    it('falls back to an empty cell when the date pipe returns null', async () => {
      datePipe.transform.and.returnValue(null);
      const component = await init('/monitoring/statistic/inbound');
      statuses$.next([status({ name: 'a', lastMessageAt: 5 })]);
      expect((await rows(component))[0].lastMessageDisplay).toBe('');
      component.ngOnDestroy();
    });

    it('exposes loading and error from the state', async () => {
      const component = create();
      component.state$.next({ mappingStatuses: [], isLoading: true, error: 'e' });
      expect(await firstValueFrom(component.isLoading$)).toBeTrue();
      expect(await firstValueFrom(component.error$)).toBe('e');
    });
  });

  describe('refresh and reset', () => {
    it('refresh asks the backend to recompute the status and ends loading', async () => {
      const component = create();
      await component.refreshStatisticsMapping();
      expect(shared.runOperation).toHaveBeenCalledWith({ operation: Operation.REFRESH_STATUS_MAPPING });
      expect(component.state$.value.isLoading).toBeFalse();
    });

    it('refresh reports a failure', async () => {
      shared.runOperation.and.rejectWith(new Error('down'));
      const component = create();
      await component.refreshStatisticsMapping();
      expect(alert.danger).toHaveBeenCalledWith('Failed to refresh mapping status');
      expect(component.state$.value.error).toBe('down');
      expect(component.state$.value.isLoading).toBeFalse();
    });

    function popover(confirms: boolean): { popover: PopoverConfirmComponent; shown: jasmine.Spy } {
      const shown = jasmine.createSpy('show').and.callFake((buttons: PopoverConfirmButtons[]) =>
        buttons[confirms ? 1 : 0].action()
      );
      return { popover: { show: shown } as unknown as PopoverConfirmComponent, shown };
    }

    it('reset does nothing when the popover is cancelled', async () => {
      const { popover: p, shown } = popover(false);
      const component = create();
      await component.resetStatisticsMapping(p);
      expect(shown).toHaveBeenCalled();
      expect(shared.runOperation).not.toHaveBeenCalled();
    });

    it('reset, once confirmed, resets and then refreshes, and announces success', async () => {
      const { popover: p } = popover(true);
      const component = create();

      await component.resetStatisticsMapping(p);

      expect(p.title).toBe('Reset mapping statistic');
      expect(shared.runOperation.calls.allArgs().map(a => a[0].operation)).toEqual([
        Operation.RESET_STATISTICS_MAPPING,
        Operation.REFRESH_STATUS_MAPPING
      ]);
      expect(alert.success).toHaveBeenCalledWith('Mapping statistic reset successfully.');
      expect(component.state$.value.isLoading).toBeFalse();
    });

    it('reset stops after a failed reset call and reports the status', async () => {
      shared.runOperation.and.resolveTo({ status: 500 } as never);
      const component = create();

      await component.resetStatisticsMapping(popover(true).popover);

      expect(shared.runOperation).toHaveBeenCalledTimes(1);
      expect(component.state$.value.error).toBe('Reset failed with status: 500');
      expect(alert.success).not.toHaveBeenCalled();
      expect(alert.danger).toHaveBeenCalledWith('Failed to reset mapping statistic');
    });

    it('reset reports a failed refresh after a successful reset', async () => {
      shared.runOperation.and.returnValues(
        Promise.resolve({ status: 200 } as never),
        Promise.resolve({ status: 404 } as never)
      );
      const component = create();

      await component.resetStatisticsMapping(popover(true).popover);

      expect(component.state$.value.error).toBe('Refresh after reset failed with status: 404');
      expect(alert.success).not.toHaveBeenCalled();
    });
  });

  it('keeps a BehaviorSubject state so late subscribers see the current rows', async () => {
    const component = await init('/monitoring/statistic/inbound');
    expect(component.state$ instanceof BehaviorSubject).toBeTrue();
    component.ngOnDestroy();
  });
});
