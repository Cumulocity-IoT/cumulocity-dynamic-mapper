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
import { fakeAsync, flushMicrotasks } from '@angular/core/testing';
import { FormBuilder } from '@angular/forms';
import { ActivatedRoute } from '@angular/router';
import { EventService, IEvent, IResultList, InventoryService } from '@c8y/client';
import { AlertService, RealtimeSubjectService } from '@c8y/ngx-components';
import { Subject } from 'rxjs';
import '../../shared';
import { LoggingEventType, LoggingEventTypeMap, SharedService } from '../../shared';
import { ConfirmationModalService } from '../../shared/service/confirmation-modal.service';
import { MappingServiceEventComponent } from './mapping-service-event.component';

const event = (id: string, extra: Record<string, unknown> = {}): IEvent =>
  ({ id, type: 'd11r_mappingLoadingErrorEvent', time: '2026-01-01T00:00:00.000Z', text: `event ${id}`, ...extra }) as unknown as IEvent;

const page = (data: IEvent[], paging: Record<string, unknown> = { currentPage: 1, nextPage: 2, totalPages: 3 }) =>
  ({ data, paging }) as unknown as IResultList<IEvent>;

describe('MappingServiceEventComponent', () => {
  let events: jasmine.SpyObj<EventService>;
  let inventory: jasmine.SpyObj<InventoryService>;
  let shared: jasmine.SpyObj<SharedService>;
  let alert: jasmine.SpyObj<AlertService>;
  let confirm: jasmine.SpyObj<ConfirmationModalService>;
  let cdr: jasmine.SpyObj<ChangeDetectorRef>;
  let live$: Subject<{ data: IEvent }>;
  let reconnect$: Subject<void>;
  let realtime: { onAll$: jasmine.Spy; reconnect$: Subject<void>; stop: jasmine.Spy };
  let queryType: string | null;
  let component: MappingServiceEventComponent;

  function create(): MappingServiceEventComponent {
    const c = new MappingServiceEventComponent(
      events,
      inventory,
      shared,
      new FormBuilder(),
      { snapshot: { queryParamMap: { get: () => queryType } } } as unknown as ActivatedRoute,
      alert,
      confirm,
      cdr,
      {} as RealtimeSubjectService
    );
    // The real service talks to the c8y realtime socket
    (c as unknown as { eventRealtimeService: unknown }).eventRealtimeService = realtime;
    return c;
  }

  /** Subscribes like the template would and records each emission. */
  function observe(c: MappingServiceEventComponent): IResultList<IEvent>[] {
    const seen: IResultList<IEvent>[] = [];
    c.events$.subscribe(r => seen.push(r));
    return seen;
  }

  beforeEach(() => {
    events = jasmine.createSpyObj<EventService>('EventService', ['list']);
    events.list.and.resolveTo(page([event('1'), event('2')]) as never);
    inventory = jasmine.createSpyObj<InventoryService>('InventoryService', ['detail', 'delete']);
    shared = jasmine.createSpyObj<SharedService>('SharedService', ['getDynamicMappingServiceAgent']);
    shared.getDynamicMappingServiceAgent.and.resolveTo('agent-1');
    alert = jasmine.createSpyObj<AlertService>('AlertService', ['success', 'danger']);
    confirm = jasmine.createSpyObj<ConfirmationModalService>('ConfirmationModalService', ['confirmDeletion']);
    cdr = jasmine.createSpyObj<ChangeDetectorRef>('ChangeDetectorRef', ['markForCheck']);
    live$ = new Subject();
    reconnect$ = new Subject();
    realtime = { onAll$: jasmine.createSpy('onAll$').and.returnValue(live$), reconnect$, stop: jasmine.createSpy('stop') };
    queryType = null;
    spyOn(console, 'error');
    component = create();
  });

  describe('loading', () => {
    it('lists the events of the mapper agent with the base filter and clears the loading flag', fakeAsync(() => {
      component.ngOnInit();
      const seen = observe(component);
      flushMicrotasks();

      expect(events.list).toHaveBeenCalledWith({ pageSize: 1000, withTotalPages: true, source: 'agent-1' });
      expect(seen[seen.length - 1].data.map(e => e.id)).toEqual(['1', '2']);
      expect(component.isLoading$.value).toBeFalse();
      expect(component.error$.value).toBeNull();
      component.ngOnDestroy();
    }));

    it('shows an error and an empty list when loading fails', fakeAsync(() => {
      events.list.and.rejectWith(new Error('500'));
      component.ngOnInit();
      const seen = observe(component);
      flushMicrotasks();

      expect(component.error$.value).toBe('Failed to load service events. Please try again.');
      expect(component.isLoading$.value).toBeFalse();
      expect(seen[seen.length - 1].data).toEqual([]);
      component.ngOnDestroy();
    }));

    it('exposes the distinct, sorted subjects of the loaded page', fakeAsync(() => {
      events.list.and.resolveTo(page([
        event('1', { d11r_connector: { connectorName: 'zeta' } }),
        event('2', { d11r_connector: { connectorName: 'alpha' } }),
        event('3', { d11r_connector: { connectorName: 'zeta' } }),
        event('4')
      ]) as never);
      component.ngOnInit();
      let subjects: string[] = [];
      component.subjectOptions$.subscribe(s => (subjects = s));
      flushMicrotasks();

      expect(subjects).toEqual(['alpha', 'zeta']);
      component.ngOnDestroy();
    }));
  });

  describe('type filter', () => {
    it('adds the event type to the query when a type is selected and removes it for ALL', fakeAsync(() => {
      component.ngOnInit();
      observe(component);
      flushMicrotasks();

      component.filterForm.get('type').setValue(LoggingEventType.CACHE_EVENT_TYPE);
      flushMicrotasks();
      expect(events.list.calls.mostRecent().args[0]).toEqual(jasmine.objectContaining({ type: 'd11r_cacheEvent' }));

      component.filterForm.get('type').setValue('ALL');
      flushMicrotasks();
      expect('type' in events.list.calls.mostRecent().args[0]).toBeFalse();
      component.ngOnDestroy();
    }));

    it('ignores an empty selection', () => {
      const next = spyOn(component.filterSubject$, 'next');
      component.onFilterMappingServiceEventSelect('');
      expect(next).not.toHaveBeenCalled();
    });

    it('pre-selects the type from the query parameter and loads once with it', fakeAsync(() => {
      queryType = LoggingEventType.CACHE_EVENT_TYPE;
      component = create();
      component.ngOnInit();
      observe(component);
      flushMicrotasks();

      expect(component.filterForm.get('type').value).toBe(LoggingEventType.CACHE_EVENT_TYPE);
      expect(events.list.calls.allArgs().every(a => (a[0] as Record<string, unknown>)['type'] === 'd11r_cacheEvent')).toBeTrue();
      component.ngOnDestroy();
    }));

    it('ignores an unknown type parameter', fakeAsync(() => {
      queryType = 'NOPE';
      component = create();
      component.ngOnInit();
      observe(component);
      flushMicrotasks();

      expect(component.filterForm.get('type').value).toBe('ALL');
      component.ngOnDestroy();
    }));
  });

  describe('date filters', () => {
    it('sends ISO dates and reloads', fakeAsync(() => {
      component.ngOnInit();
      observe(component);
      flushMicrotasks();

      component.filterForm.get('dateFrom').setValue(new Date('2026-02-01T10:00:00Z'));
      component.filterForm.get('dateTo').setValue(new Date('2026-02-02T10:00:00Z'));
      flushMicrotasks();

      expect(events.list.calls.mostRecent().args[0]).toEqual(jasmine.objectContaining({
        dateFrom: '2026-02-01T10:00:00.000Z',
        dateTo: '2026-02-02T10:00:00.000Z'
      }));
      component.ngOnDestroy();
    }));

    it('does not reload when a date is cleared', fakeAsync(() => {
      component.ngOnInit();
      observe(component);
      flushMicrotasks();
      component.filterForm.get('dateFrom').setValue(new Date('2026-02-01T10:00:00Z'));
      flushMicrotasks();
      events.list.calls.reset();

      component.filterForm.get('dateFrom').setValue(null);
      flushMicrotasks();

      expect(events.list).not.toHaveBeenCalled();
      component.ngOnDestroy();
    }));

    it('resetFilters clears the form and the date/type query parameters', fakeAsync(() => {
      component.ngOnInit();
      observe(component);
      flushMicrotasks();
      component.filterForm.patchValue({ type: LoggingEventType.CACHE_EVENT_TYPE, dateFrom: new Date(), severity: 'error', search: 'x' });
      flushMicrotasks();

      component.resetFilters();
      flushMicrotasks();

      expect(component.filterForm.getRawValue()).toEqual({
        type: 'ALL', dateFrom: null, dateTo: null, onlyOpenSessions: false, onlyErrors: false,
        severity: 'ALL', subject: 'ALL', search: ''
      });
      expect(events.list.calls.mostRecent().args[0]).toEqual({ pageSize: 1000, withTotalPages: true, source: 'agent-1' });
      expect(component.activeAdvancedFilterCount).toBe(0);
      component.ngOnDestroy();
    }));
  });

  describe('client-side filters', () => {
    const sessionOpen = event('open', { d11r_connectorStatusLog: { sessionClosed: false, hadError: false } });
    const sessionClosedErr = event('closed', { d11r_connectorStatusLog: { sessionClosed: true, hadError: true } });
    const warning = event('warn', { d11r_metadata: { component: 'd11r_cache', severity: 'warning' }, d11r_cache: { cache: 'inventory' } });

    function load(): IResultList<IEvent>[] {
      events.list.and.resolveTo(page([sessionOpen, sessionClosedErr, warning, event('plain', { text: 'Needle in text' })]) as never);
      component.ngOnInit();
      const seen = observe(component);
      flushMicrotasks();
      return seen;
    }
    const ids = (seen: IResultList<IEvent>[]) => seen[seen.length - 1].data.map(e => e.id);

    it('shows everything without filters and keeps server paging', fakeAsync(() => {
      const seen = load();
      expect(ids(seen)).toEqual(['open', 'closed', 'warn', 'plain']);
      expect(seen[seen.length - 1].paging.nextPage).toBe(2);
      component.ngOnDestroy();
    }));

    it('onlyOpenSessions keeps only events whose session is explicitly still open', fakeAsync(() => {
      const seen = load();
      component.filterForm.patchValue({ onlyOpenSessions: true });
      expect(ids(seen)).toEqual(['open']);
      component.ngOnDestroy();
    }));

    it('onlyErrors keeps only sessions that had an error', fakeAsync(() => {
      const seen = load();
      component.filterForm.patchValue({ onlyErrors: true });
      expect(ids(seen)).toEqual(['closed']);
      component.ngOnDestroy();
    }));

    it('filters by severity, using the default severity of the event type when there is no metadata', fakeAsync(() => {
      const seen = load();
      component.filterForm.patchValue({ severity: 'warning' });
      expect(ids(seen)).toEqual(['warn']);
      component.filterForm.patchValue({ severity: 'error' });
      // d11r_mappingLoadingErrorEvent is an error type in the map
      expect(ids(seen)).toEqual(['open', 'closed', 'plain']);
      component.ngOnDestroy();
    }));

    it('filters by subject', fakeAsync(() => {
      const seen = load();
      component.filterForm.patchValue({ subject: 'inventory' });
      expect(ids(seen)).toEqual(['warn']);
      component.ngOnDestroy();
    }));

    it('searches the text and the subject, case-insensitively and trimmed', fakeAsync(() => {
      const seen = load();
      component.filterForm.patchValue({ search: '  NEEDLE ' });
      expect(ids(seen)).toEqual(['plain']);
      component.filterForm.patchValue({ search: 'INVENTORY' });
      expect(ids(seen)).toEqual(['warn']);
      component.ngOnDestroy();
    }));

    it('reports the page as the last one while a local filter is active so load-more cannot bypass it', fakeAsync(() => {
      const seen = load();
      component.filterForm.patchValue({ onlyErrors: true });
      const last = seen[seen.length - 1];
      expect(last.paging.nextPage).toBeNull();
      expect(last.paging.totalPages).toBe(1);
      component.ngOnDestroy();
    }));

    it('counts the advanced filters for the badge', () => {
      component.filterForm.patchValue({ subject: 'x', dateFrom: new Date(), onlyErrors: true });
      expect(component.activeAdvancedFilterCount).toBe(3);
    });
  });

  describe('realtime', () => {
    it('prepends a pushed event and replaces an already listed one in place', fakeAsync(() => {
      component.ngOnInit();
      const seen = observe(component);
      flushMicrotasks();

      live$.next({ data: event('3') });
      expect(seen[seen.length - 1].data.map(e => e.id)).toEqual(['3', '1', '2']);

      live$.next({ data: event('2', { text: 'updated' }) });
      const last = seen[seen.length - 1].data;
      expect(last.map(e => e.id)).toEqual(['3', '1', '2']);
      expect(last[2].text).toBe('updated');
      expect(realtime.onAll$).toHaveBeenCalledWith('agent-1');
      component.ngOnDestroy();
    }));

    it('drops pushed events that do not match the active type filter', fakeAsync(() => {
      component.ngOnInit();
      const seen = observe(component);
      flushMicrotasks();
      component.filterForm.get('type').setValue(LoggingEventType.CACHE_EVENT_TYPE);
      flushMicrotasks();

      live$.next({ data: event('x', { type: 'd11r_mappingLoadingErrorEvent' }) });
      expect(seen[seen.length - 1].data.map(e => e.id)).not.toContain('x');
      live$.next({ data: event('y', { type: 'd11r_cacheEvent' }) });
      expect(seen[seen.length - 1].data.map(e => e.id)).toContain('y');
      component.ngOnDestroy();
    }));

    it('drops pushed events outside the date range', fakeAsync(() => {
      component.ngOnInit();
      const seen = observe(component);
      flushMicrotasks();
      component.filterForm.get('dateFrom').setValue(new Date('2026-06-01T00:00:00Z'));
      component.filterForm.get('dateTo').setValue(new Date('2026-06-30T00:00:00Z'));
      flushMicrotasks();

      live$.next({ data: event('old', { time: '2026-01-01T00:00:00.000Z' }) });
      live$.next({ data: event('late', { time: '2026-12-01T00:00:00.000Z' }) });
      live$.next({ data: event('in', { time: '2026-06-15T00:00:00.000Z' }) });

      expect(seen[seen.length - 1].data.map(e => e.id).filter(id => ['old', 'late', 'in'].includes(String(id)))).toEqual(['in']);
      component.ngOnDestroy();
    }));

    it('keeps the list when the realtime stream fails', fakeAsync(() => {
      component.ngOnInit();
      const seen = observe(component);
      flushMicrotasks();

      live$.error(new Error('socket closed'));

      expect(console.error).toHaveBeenCalledWith('Realtime service events failed:', jasmine.any(Error));
      expect(seen[seen.length - 1].data.map(e => e.id)).toEqual(['1', '2']);
      component.ngOnDestroy();
    }));

    it('reloads on reconnect and when realtime is switched back on, not when it is switched off', fakeAsync(() => {
      component.ngOnInit();
      observe(component);
      flushMicrotasks();
      events.list.calls.reset();

      reconnect$.next();
      flushMicrotasks();
      expect(events.list).toHaveBeenCalledTimes(1);

      component.onRealtimeToggle(true);
      flushMicrotasks();
      expect(events.list).toHaveBeenCalledTimes(2);

      component.onRealtimeToggle(false);
      flushMicrotasks();
      expect(events.list).toHaveBeenCalledTimes(2);
      component.ngOnDestroy();
    }));

    it('stops realtime and completes its streams on destroy', () => {
      component.ngOnInit();
      let loadingDone = false;
      component.isLoading$.subscribe({ complete: () => (loadingDone = true) });

      component.ngOnDestroy();

      expect(realtime.stop).toHaveBeenCalled();
      expect(loadingDone).toBeTrue();
    });
  });

  describe('event helpers', () => {
    it('getSeverity prefers metadata, then the type default, then info', () => {
      expect(component.getSeverity(event('a', { d11r_metadata: { severity: 'warning' } }))).toBe('warning');
      expect(component.getSeverity(event('b'))).toBe(LoggingEventTypeMap[LoggingEventType.MAPPING_LOADING_ERROR_EVENT_TYPE].severity);
      expect(component.getSeverity(event('c', { type: 'unknown' }))).toBe('info');
    });

    it('extracts the managed object id and connector history, or null', () => {
      expect(component.extractManagedObjectId(event('a', { d11r_system: { id: '42' } }))).toBe('42');
      expect(component.extractManagedObjectId(event('a'))).toBeNull();
      expect(component.getConnectorStatusHistory(event('a'))).toBeNull();
      const history = { sessionClosed: false };
      expect(component.getConnectorStatusHistory(event('a', { d11r_connectorStatusLog: history }))).toEqual(history as never);
    });

    it('builds the grouped type list without ALL', () => {
      const flat = component.typeGroups.flatMap(g => g.types);
      expect(flat).not.toContain(LoggingEventType.ALL);
      expect(flat.length).toBe(Object.keys(LoggingEventTypeMap).length - 1);
      expect(component.typeGroups.find(g => g.component === 'Cache').types).toContain(LoggingEventType.CACHE_EVENT_TYPE);
    });
  });

  describe('deleting a mapping', () => {
    const notLoaded = event('e', { text: 'Mapping X was not loaded', d11r_system: { id: '7' } });

    it('only offers deletion for mappings that were not loaded', () => {
      expect(component.isDeletableMapping(notLoaded)).toBeTrue();
      expect(component.isDeletableMapping(event('e', { text: 'was loaded', d11r_system: { id: '7' } }))).toBeFalse();
      expect(component.isDeletableMapping(event('e', { text: 'was not loaded' }))).toBeFalse();
    });

    it('deletes the managed object after confirmation and hides the button afterwards', async () => {
      confirm.confirmDeletion.and.resolveTo(true);
      inventory.delete.and.resolveTo({} as never);

      await component.deleteMapping(notLoaded);

      expect(confirm.confirmDeletion).toHaveBeenCalledWith('mapping');
      expect(inventory.delete).toHaveBeenCalledWith('7');
      expect(alert.success).toHaveBeenCalledWith('Mapping deleted.');
      expect(component.isDeletableMapping(notLoaded)).toBeFalse();
      expect(cdr.markForCheck).toHaveBeenCalled();
    });

    it('does nothing when the user declines', async () => {
      confirm.confirmDeletion.and.resolveTo(false);
      await component.deleteMapping(notLoaded);
      expect(inventory.delete).not.toHaveBeenCalled();
      expect(component.isDeletableMapping(notLoaded)).toBeTrue();
    });

    it('does not even ask for events without a managed object', async () => {
      await component.deleteMapping(event('e'));
      expect(confirm.confirmDeletion).not.toHaveBeenCalled();
    });

    it('reports a failed delete and keeps the button', async () => {
      confirm.confirmDeletion.and.resolveTo(true);
      inventory.delete.and.rejectWith(new Error('forbidden'));

      await component.deleteMapping(notLoaded);

      expect(alert.danger).toHaveBeenCalledWith('Failed to delete mapping', 'forbidden');
      expect(component.isDeletableMapping(notLoaded)).toBeTrue();
    });

    it('stringifies a non-Error failure', async () => {
      confirm.confirmDeletion.and.resolveTo(true);
      inventory.delete.and.rejectWith('plain text');
      await component.deleteMapping(notLoaded);
      expect(alert.danger).toHaveBeenCalledWith('Failed to delete mapping', 'plain text');
    });
  });

  describe('downloads', () => {
    it('skip events without a managed object (saveAs itself is not exercised: it would start a real download)', async () => {
      await component.downloadMapping(event('e'));
      await component.downloadMappingMo(event('e'));
      expect(inventory.detail).not.toHaveBeenCalled();
    });
  });
});
