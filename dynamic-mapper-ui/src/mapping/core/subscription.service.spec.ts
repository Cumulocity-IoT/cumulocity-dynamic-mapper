import { TestBed } from '@angular/core/testing';
import { FetchClient } from '@c8y/client';
import { AlertService } from '@c8y/ngx-components';
import { BASE_URL, Direction, PATH_SUBSCRIPTION_ENDPOINT, SharedService } from '../../shared';
import {
  NotificationSubscriptionRequest,
  NotificationSubscriptionResponse,
  SubscriptionStatus
} from '../../shared/mapping/notification-subscription.model';
import { SubscriptionError, SubscriptionService, ValidationError } from './subscription.service';

const BASE = `${BASE_URL}/${PATH_SUBSCRIPTION_ENDPOINT}`;

function res(body: unknown, status = 200, statusText = ''): Response {
  const make = (): Response =>
    ({
      ok: status >= 200 && status < 300,
      status,
      statusText,
      json: () => (body === undefined ? Promise.reject(new SyntaxError('no body')) : Promise.resolve(body)),
      clone: make
    }) as unknown as Response;
  return make();
}

describe('SubscriptionService', () => {
  let service: SubscriptionService;
  let fetchSpy: jasmine.Spy;
  let shared: jasmine.SpyObj<SharedService>;
  let alert: jasmine.SpyObj<AlertService>;

  const request = { api: 'ALL', subscriptionName: 'S', devices: [{ id: '1' }] } as unknown as NotificationSubscriptionRequest;

  beforeEach(() => {
    fetchSpy = jasmine.createSpy('fetch');
    shared = jasmine.createSpyObj<SharedService>('SharedService', ['getFeatures']);
    shared.getFeatures.and.resolveTo({ outputMappingEnabled: true } as never);
    alert = jasmine.createSpyObj<AlertService>('AlertService', ['add']);
    TestBed.configureTestingModule({
      providers: [
        { provide: FetchClient, useValue: { fetch: fetchSpy } },
        { provide: SharedService, useValue: shared },
        { provide: AlertService, useValue: alert }
      ]
    });
    service = TestBed.inject(SubscriptionService);
  });

  describe('write operations', () => {
    it('updateSubscriptionDevice PUTs the JSON body, with an encoded subscription name when given', async () => {
      fetchSpy.and.resolveTo(res({ status: 'OK' }));

      const result = await service.updateSubscriptionDevice(request, 'a b');

      expect(result as unknown).toEqual({ status: 'OK' });
      const [url, init] = fetchSpy.calls.mostRecent().args;
      expect(url).toBe(`${BASE}?subscription=a%20b`);
      expect(init.method).toBe('PUT');
      expect(init.headers).toEqual({ 'content-type': 'application/json' });
      expect(JSON.parse(init.body)).toEqual(JSON.parse(JSON.stringify(request)));
    });

    it('updateSubscriptionDevice omits the query when no subscription is given', async () => {
      fetchSpy.and.resolveTo(res({}));
      await service.updateSubscriptionDevice(request);
      expect(fetchSpy.calls.mostRecent().args[0]).toBe(BASE);
    });

    it('group and type updates use their own paths', async () => {
      fetchSpy.and.resolveTo(res({}));
      await service.updateSubscriptionByDeviceGroup(request);
      expect(fetchSpy.calls.mostRecent().args[0]).toBe(`${BASE}/group`);
      await service.updateSubscriptionByDeviceType(request);
      expect(fetchSpy.calls.mostRecent().args[0]).toBe(`${BASE}/type`);
      expect(fetchSpy.calls.mostRecent().args[1].method).toBe('PUT');
    });

    it('createSubscription POSTs to the base path', async () => {
      fetchSpy.and.resolveTo(res({ ok: 1 }));
      await service.createSubscription(request);
      const [url, init] = fetchSpy.calls.mostRecent().args;
      expect(url).toBe(BASE);
      expect(init.method).toBe('POST');
    });

    it('resyncTypeSubscription POSTs with the encoded type and resolves to void', async () => {
      fetchSpy.and.resolveTo(res(undefined, 202));
      await expectAsync(service.resyncTypeSubscription('c8y/Type A')).toBeResolvedTo(undefined);
      const [url, init] = fetchSpy.calls.mostRecent().args;
      expect(url).toBe(`${BASE}/type/resync?type=c8y%2FType%20A`);
      expect(init.method).toBe('POST');
    });

    it('deleteSubscriptionDevice sends a DELETE by device id and subscription', async () => {
      fetchSpy.and.resolveTo(res(undefined, 204));
      await service.deleteSubscriptionDevice({ id: '42' }, 'Sub');
      const [url, init] = fetchSpy.calls.mostRecent().args;
      expect(url).toBe(`${BASE}/42?subscription=Sub`);
      expect(init.method).toBe('DELETE');
    });

    it('deleteSubscriptionDevice rejects a missing id without calling the backend', async () => {
      await expectAsync(service.deleteSubscriptionDevice({} as never, 'Sub')).toBeRejectedWith(
        jasmine.any(ValidationError)
      );
      expect(fetchSpy).not.toHaveBeenCalled();
    });

    it('deleteSubscriptionDeviceGroup validates the id and sends a DELETE to the group path', async () => {
      await expectAsync(service.deleteSubscriptionDeviceGroup(undefined as never)).toBeRejectedWith(
        jasmine.any(ValidationError)
      );
      expect(fetchSpy).not.toHaveBeenCalled();

      fetchSpy.and.resolveTo(res(undefined, 204));
      await service.deleteSubscriptionDeviceGroup({ id: 'g1' });
      expect(fetchSpy.calls.mostRecent().args[0]).toBe(`${BASE}/group/g1`);
    });
  });

  describe('read operations', () => {
    it('getSubscriptionDevice returns null without calling the backend when outbound is disabled', async () => {
      shared.getFeatures.and.resolveTo({ outputMappingEnabled: false } as never);
      expect(await service.getSubscriptionDevice('S')).toBeNull();
      expect(await service.getSubscriptionByDeviceGroup()).toBeNull();
      expect(await service.getSubscriptionByDeviceType()).toBeNull();
      expect(fetchSpy).not.toHaveBeenCalled();
    });

    it('getSubscriptionDevice builds paging, search and sort query parameters', async () => {
      fetchSpy.and.resolveTo(res({ devices: [] }));
      await service.getSubscriptionDevice('S', 2, 50, 'a&b', 'name', 'desc');
      expect(fetchSpy.calls.mostRecent().args[0]).toBe(
        `${BASE}?subscription=S&currentPage=2&pageSize=50&withTotalPages=true&search=a%26b&sortBy=name&sortDir=desc`
      );
    });

    it('getSubscriptionDevice sends only the subscription when no options are given, and defaults sortDir to asc', async () => {
      fetchSpy.and.resolveTo(res({}));
      await service.getSubscriptionDevice('S');
      expect(fetchSpy.calls.mostRecent().args[0]).toBe(`${BASE}?subscription=S`);
      await service.getSubscriptionDevice('S', undefined, undefined, undefined, 'name');
      expect(fetchSpy.calls.mostRecent().args[0]).toBe(`${BASE}?subscription=S&sortBy=name&sortDir=asc`);
    });

    it('group and type reads use GET on their paths', async () => {
      fetchSpy.and.resolveTo(res({ types: ['t'] }));
      await service.getSubscriptionByDeviceGroup();
      expect(fetchSpy.calls.mostRecent().args[0]).toBe(`${BASE}/group`);
      await service.getSubscriptionByDeviceType();
      expect(fetchSpy.calls.mostRecent().args[0]).toBe(`${BASE}/type`);
      expect(fetchSpy.calls.mostRecent().args[1].method).toBe('GET');
    });

    it('getAllSubscriptions maps failed parts to null while keeping the successful ones', async () => {
      spyOn(console, 'error');
      fetchSpy.and.callFake((url: string) =>
        Promise.resolve(
          url.endsWith('/group') ? res({ message: 'nope' }, 500) : res({ from: url.replace(BASE, '') || 'root' })
        )
      );

      const all = await service.getAllSubscriptions();

      expect(all.groups).toBeNull();
      expect(all.types as unknown).toEqual({ from: '/type' });
      expect(all.devices as unknown).toEqual({ from: `?subscription=${service.STATIC_DEVICE_SUBSCRIPTION}` });
      expect(all.dynamicDevices as unknown).toEqual({ from: `?subscription=${service.DYNAMIC_DEVICE_SUBSCRIPTION}` });
    });
  });

  describe('error handling', () => {
    const cases: Array<[number, string]> = [
      [400, 'Invalid request data'],
      [401, 'Unauthorized access'],
      [403, 'Insufficient permissions'],
      [404, 'Resource not found or outbound mapping disabled'],
      [409, 'Subscription conflict'],
      [422, 'Validation failed'],
      [500, 'Internal server error'],
      [418, 'HTTP 418']
    ];
    for (const [status, text] of cases) {
      it(`maps HTTP ${status} to a SubscriptionError mentioning "${text}"`, async () => {
        fetchSpy.and.resolveTo(res({ message: 'backend says no' }, status));
        const error = (await service.createSubscription(request).catch(e => e)) as SubscriptionError;
        expect(error).toEqual(jasmine.any(SubscriptionError));
        expect(error.statusCode).toBe(status);
        expect(error.message).toBe(`Failed to createSubscription: ${text} (backend says no)`);
      });
    }

    it('falls back to the status text when the error body is not JSON', async () => {
      fetchSpy.and.resolveTo(res(undefined, 503, 'Service Unavailable'));
      const error = (await service.createSubscription(request).catch(e => e)) as SubscriptionError;
      expect(error.message).toBe('Failed to createSubscription: HTTP 503 (Service Unavailable)');
    });

    it('wraps network failures without a status code and keeps the original error', async () => {
      const cause = new Error('network down');
      fetchSpy.and.rejectWith(cause);
      const error = (await service.createSubscription(request).catch(e => e)) as SubscriptionError;
      expect(error.statusCode).toBeUndefined();
      expect(error.originalError).toBe(cause);
      expect(error.message).toBe('Failed to createSubscription: network down');
    });
  });

  describe('loading state', () => {
    it('is true while the operation runs and false afterwards, also on failure', async () => {
      const seen: boolean[] = [];
      service.isSubscriptionOperationLoading('createSubscription').subscribe(v => seen.push(v));
      fetchSpy.and.resolveTo(res({}));
      await service.createSubscription(request);
      fetchSpy.and.rejectWith(new Error('x'));
      await service.createSubscription(request).catch(() => undefined);
      expect(seen).toEqual([false, true, false, true, false]);
    });
  });

  describe('validateSubscriptionOutbound', () => {
    function stub(parts: Partial<Record<'static' | 'dynamic' | 'group' | 'type', unknown>>) {
      fetchSpy.and.callFake((url: string) => {
        if (url.endsWith('/group')) return Promise.resolve(res(parts.group ?? {}));
        if (url.endsWith('/type')) return Promise.resolve(res(parts.type ?? {}));
        const key = url.includes(service.DYNAMIC_DEVICE_SUBSCRIPTION) ? 'dynamic' : 'static';
        return Promise.resolve(res(parts[key] ?? {}));
      });
    }

    it('is always true for inbound, without any backend call', async () => {
      expect(await service.validateSubscriptionOutbound(Direction.INBOUND)).toBeTrue();
      expect(fetchSpy).not.toHaveBeenCalled();
    });

    it('is true without a warning when outbound mapping is disabled', async () => {
      shared.getFeatures.and.resolveTo({ outputMappingEnabled: false } as never);
      expect(await service.validateSubscriptionOutbound(Direction.OUTBOUND)).toBeTrue();
      expect(alert.add).not.toHaveBeenCalled();
    });

    it('warns and returns false when nothing is subscribed', async () => {
      stub({ static: { devices: [] }, dynamic: { devices: [] }, group: { devices: [] }, type: { types: [] } });
      expect(await service.validateSubscriptionOutbound(Direction.OUTBOUND)).toBeFalse();
      expect(alert.add).toHaveBeenCalledTimes(1);
      expect(alert.add.calls.mostRecent().args[0].type).toBe('info');
    });

    for (const source of ['static', 'dynamic', 'group', 'type'] as const) {
      it(`accepts a subscription present only in the ${source} source`, async () => {
        const present = source === 'type' ? { types: ['t'] } : { devices: [{ id: '1' }] };
        stub({ static: { devices: [] }, dynamic: { devices: [] }, [source]: present });
        expect(await service.validateSubscriptionOutbound(Direction.OUTBOUND)).toBeTrue();
        expect(alert.add).not.toHaveBeenCalled();
      });
    }
  });

  describe('createOptimisticResponse', () => {
    it('copies the request fields and defaults the status to PENDING', () => {
      const response: NotificationSubscriptionResponse = service.createOptimisticResponse(request);
      expect(response.status).toBe(SubscriptionStatus.PENDING);
      expect(response.subscriptionName).toBe('S');
      expect(response.devices).toBe(request.devices);
    });

    it('uses an explicit status', () => {
      expect(service.createOptimisticResponse(request, SubscriptionStatus.ERROR).status).toBe(
        SubscriptionStatus.ERROR
      );
    });
  });
});
