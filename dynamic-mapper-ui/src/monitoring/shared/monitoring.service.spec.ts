import { TestBed } from '@angular/core/testing';
import { FetchClient, InventoryService } from '@c8y/client';
import { RealtimeSubjectService } from '@c8y/ngx-components';
import { Subject } from 'rxjs';
import { BASE_URL, MAPPING_FRAGMENT, SharedService } from '../../shared';
import { MonitoringService } from './monitoring.service';

interface FakeRealtime {
  start: jasmine.Spy;
  stop: jasmine.Spy;
  onAll$: jasmine.Spy;
  reconnect$: Subject<void>;
}

function jsonResponse(body: unknown, ok = true, status = 200): Response {
  return { ok, status, json: () => Promise.resolve(body) } as unknown as Response;
}

describe('MonitoringService', () => {
  let service: MonitoringService;
  let fetchSpy: jasmine.Spy;
  let inventory: jasmine.SpyObj<InventoryService>;
  let shared: jasmine.SpyObj<SharedService>;
  let realtime: FakeRealtime;
  let updates$: Subject<{ data?: Record<string, unknown> }>;

  beforeEach(() => {
    fetchSpy = jasmine.createSpy('fetch');
    inventory = jasmine.createSpyObj<InventoryService>('InventoryService', ['detail']);
    shared = jasmine.createSpyObj<SharedService>('SharedService', [
      'getServiceConfiguration',
      'getDynamicMappingServiceAgent'
    ]);
    TestBed.configureTestingModule({
      providers: [
        { provide: FetchClient, useValue: { fetch: fetchSpy } },
        { provide: InventoryService, useValue: inventory },
        { provide: SharedService, useValue: shared },
        { provide: RealtimeSubjectService, useValue: {} }
      ]
    });
    service = TestBed.inject(MonitoringService);

    updates$ = new Subject();
    realtime = {
      start: jasmine.createSpy('start'),
      stop: jasmine.createSpy('stop'),
      onAll$: jasmine.createSpy('onAll$').and.returnValue(updates$),
      reconnect$: new Subject<void>()
    };
    (service as unknown as { managedObjectRealtimeService: FakeRealtime }).managedObjectRealtimeService = realtime;
  });

  describe('getCacheSize', () => {
    it('requests the encoded cache id with GET and returns a numeric body', async () => {
      fetchSpy.and.resolveTo(jsonResponse(42));
      expect(await service.getCacheSize('A B')).toBe(42);
      expect(fetchSpy).toHaveBeenCalledWith(`${BASE_URL}/cache?cacheId=A%20B`, { method: 'GET' });
    });

    it('coerces numeric strings and falls back to 0 for null/empty bodies', async () => {
      fetchSpy.and.resolveTo(jsonResponse('7'));
      expect(await service.getCacheSize('c')).toBe(7);
      fetchSpy.and.resolveTo(jsonResponse(null));
      expect(await service.getCacheSize('c')).toBe(0);
      fetchSpy.and.resolveTo(jsonResponse(''));
      expect(await service.getCacheSize('c')).toBe(0);
    });

    it('yields NaN for a non-numeric body (current behaviour)', async () => {
      fetchSpy.and.resolveTo(jsonResponse('abc'));
      expect(await service.getCacheSize('c')).toBeNaN();
    });

    it('throws with the status for a non-ok response and logs it', async () => {
      const err = spyOn(console, 'error');
      fetchSpy.and.resolveTo(jsonResponse({}, false, 503));
      await expectAsync(service.getCacheSize('c')).toBeRejectedWithError('Failed to fetch cache size: 503');
      expect(err).toHaveBeenCalled();
    });

    it('propagates network failures', async () => {
      spyOn(console, 'error');
      fetchSpy.and.rejectWith(new Error('offline'));
      await expectAsync(service.getCacheSize('c')).toBeRejectedWithError('offline');
    });
  });

  describe('getKpisDetails', () => {
    function stubSizes(sizes: Record<string, number>) {
      fetchSpy.and.callFake((url: string) => {
        const id = decodeURIComponent(url.split('cacheId=')[1]);
        return Promise.resolve(jsonResponse(sizes[id]));
      });
    }

    it('combines the three cache sizes with their configured limits', async () => {
      stubSizes({ INVENTORY_CACHE: 1, INBOUND_ID_CACHE: 2, OUTBOUND_ID_CACHE: 3 });
      shared.getServiceConfiguration.and.resolveTo({
        inventoryCacheSize: 10,
        inboundExternalIdCacheSize: 20,
        outboundExternalIdCacheSize: 30
      } as never);

      const kpis = await service.getKpisDetails();

      expect(kpis.map(k => [k.domain, k.value, k.limit])).toEqual([
        ['inventoryCache', 1, 10],
        ['inboundIdCache', 2, 20],
        ['outboundIdCache', 3, 30]
      ]);
    });

    it('defaults limits to 0 when the configuration is missing or not numeric', async () => {
      stubSizes({ INVENTORY_CACHE: 1, INBOUND_ID_CACHE: 2, OUTBOUND_ID_CACHE: 3 });
      shared.getServiceConfiguration.and.resolveTo({ inventoryCacheSize: '10' } as never);
      expect((await service.getKpisDetails()).map(k => k.limit)).toEqual([0, 0, 0]);

      shared.getServiceConfiguration.and.resolveTo(undefined as never);
      expect((await service.getKpisDetails()).map(k => k.limit)).toEqual([0, 0, 0]);
    });

    it('rejects when any single cache request fails and does not read the configuration', async () => {
      spyOn(console, 'error');
      fetchSpy.and.callFake((url: string) =>
        Promise.resolve(url.includes('INBOUND_ID_CACHE') ? jsonResponse({}, false, 500) : jsonResponse(1))
      );
      await expectAsync(service.getKpisDetails()).toBeRejectedWithError('Failed to fetch cache size: 500');
      expect(shared.getServiceConfiguration).not.toHaveBeenCalled();
    });
  });

  describe('monitoring lifecycle', () => {
    let statuses: unknown[][];

    beforeEach(() => {
      statuses = [];
      service.getMappingStatus().subscribe(s => statuses.push(s));
      shared.getDynamicMappingServiceAgent.and.resolveTo('agent-1' as never);
      inventory.detail.and.resolveTo({ data: { [MAPPING_FRAGMENT]: [{ id: 'm1' }] } } as never);
    });

    it('loads the initial status, starts realtime and publishes valid updates', async () => {
      await service.startMonitoring();

      expect(inventory.detail).toHaveBeenCalledWith('agent-1');
      expect(realtime.start).toHaveBeenCalledTimes(1);
      expect(realtime.onAll$).toHaveBeenCalledWith('agent-1');
      expect(statuses[statuses.length - 1]).toEqual([{ id: 'm1' }]);

      updates$.next({ data: { [MAPPING_FRAGMENT]: [{ id: 'm2' }] } });
      expect(statuses[statuses.length - 1]).toEqual([{ id: 'm2' }]);
    });

    it('maps updates without data or with a non-array fragment to an empty list', async () => {
      const warn = spyOn(console, 'warn');
      await service.startMonitoring();

      updates$.next({});
      expect(statuses[statuses.length - 1]).toEqual([]);
      expect(warn).toHaveBeenCalledWith('Invalid realtime update received');

      updates$.next({ data: { [MAPPING_FRAGMENT]: 'oops' } });
      expect(statuses[statuses.length - 1]).toEqual([]);
    });

    it('re-syncs on reconnect and ignores a result without an array fragment', async () => {
      await service.startMonitoring();
      inventory.detail.and.resolveTo({ data: { [MAPPING_FRAGMENT]: [{ id: 'm3' }] } } as never);
      realtime.reconnect$.next();
      await Promise.resolve();
      await Promise.resolve();
      expect(statuses[statuses.length - 1]).toEqual([{ id: 'm3' }]);

      const count = statuses.length;
      inventory.detail.and.resolveTo({ data: {} } as never);
      realtime.reconnect$.next();
      await Promise.resolve();
      await Promise.resolve();
      expect(statuses.length).toBe(count);
    });

    it('survives a failed re-sync and handles the next reconnect', async () => {
      spyOn(console, 'warn');
      await service.startMonitoring();
      inventory.detail.and.rejectWith(new Error('down'));
      realtime.reconnect$.next();
      await Promise.resolve();
      await Promise.resolve();

      inventory.detail.and.resolveTo({ data: { [MAPPING_FRAGMENT]: [{ id: 'm4' }] } } as never);
      realtime.reconnect$.next();
      await Promise.resolve();
      await Promise.resolve();
      expect(statuses[statuses.length - 1]).toEqual([{ id: 'm4' }]);
    });

    it('is ref-counted: only the last stop tears the stream down', async () => {
      await service.startMonitoring();
      await service.startMonitoring();
      expect(realtime.start).toHaveBeenCalledTimes(1);

      service.stopMonitoring();
      expect(realtime.stop).not.toHaveBeenCalled();
      updates$.next({ data: { [MAPPING_FRAGMENT]: [{ id: 'still-live' }] } });
      expect(statuses[statuses.length - 1]).toEqual([{ id: 'still-live' }]);

      service.stopMonitoring();
      expect(realtime.stop).toHaveBeenCalledTimes(1);
      const count = statuses.length;
      updates$.next({ data: { [MAPPING_FRAGMENT]: [{ id: 'after-stop' }] } });
      expect(statuses.length).toBe(count);
    });

    it('can be restarted after a full stop', async () => {
      await service.startMonitoring();
      service.stopMonitoring();
      await service.startMonitoring();
      expect(realtime.start).toHaveBeenCalledTimes(2);
    });

    it('extra stop calls do not drive the counter negative', async () => {
      service.stopMonitoring();
      service.stopMonitoring();
      await service.startMonitoring();
      await service.startMonitoring();
      service.stopMonitoring();
      expect(realtime.stop).toHaveBeenCalledTimes(2); // only the two stops without active consumers
    });

    it('fails without an agent and releases the consumer slot so a retry can start', async () => {
      spyOn(console, 'error');
      shared.getDynamicMappingServiceAgent.and.resolveTo(undefined as never);
      await expectAsync(service.startMonitoring()).toBeRejectedWithError('No mapping service agent found');
      expect(realtime.start).not.toHaveBeenCalled();

      shared.getDynamicMappingServiceAgent.and.resolveTo('agent-1' as never);
      await service.startMonitoring();
      expect(realtime.start).toHaveBeenCalledTimes(1);
    });

    it('fails when the inventory returns no data', async () => {
      spyOn(console, 'error');
      inventory.detail.and.resolveTo({ data: undefined } as never);
      await expectAsync(service.startMonitoring()).toBeRejectedWithError('No data received from inventory service');
    });
  });
});
