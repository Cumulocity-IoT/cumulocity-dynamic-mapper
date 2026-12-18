import { fakeAsync, flush, TestBed, tick } from '@angular/core/testing';
import { FetchClient } from '@c8y/client';
import { AlertService, RealtimeSubjectService } from '@c8y/ngx-components';
import { TranslateService } from '@ngx-translate/core';
import { Subject } from 'rxjs';
import {
  BASE_URL,
  DEPLOYMENT_MAP_FRAGMENT,
  Direction,
  LoggingEventType,
  LoggingEventTypeMap,
  Mapping,
  Operation,
  PATH_DEPLOYMENT_DEFINED_ENDPOINT,
  PATH_MAPPING_ENDPOINT,
  SharedService
} from '../../shared';
import { MappingValidationError } from '../../shared/mapping/mapping-validation-error';
import { MappingService } from './mapping.service';

const M = `${BASE_URL}/${PATH_MAPPING_ENDPOINT}`;

function res(body: unknown, status = 200, statusText = ''): Response {
  return {
    ok: status >= 200 && status < 300,
    status,
    statusText,
    json: () => (body === undefined ? Promise.reject(new SyntaxError('no body')) : Promise.resolve(body)),
    text: () => Promise.resolve(typeof body === 'string' ? body : JSON.stringify(body))
  } as unknown as Response;
}

interface FakeRealtime {
  active: boolean;
  start: jasmine.Spy;
  stop: jasmine.Spy;
  onAll$: jasmine.Spy;
  reconnect$: Subject<void>;
}

describe('MappingService', () => {
  let service: MappingService;
  let fetchSpy: jasmine.Spy;
  let shared: jasmine.SpyObj<SharedService> & { reloadInbound$: Subject<void>; reloadOutbound$: Subject<void> };
  let alert: jasmine.SpyObj<AlertService>;

  beforeEach(() => {
    fetchSpy = jasmine.createSpy('fetch');
    shared = Object.assign(
      jasmine.createSpyObj<SharedService>('SharedService', [
        'runOperation',
        'reloadMappings',
        'getDynamicMappingServiceAgent'
      ]),
      { reloadInbound$: new Subject<void>(), reloadOutbound$: new Subject<void>() }
    );
    alert = jasmine.createSpyObj<AlertService>('AlertService', ['danger']);
    const translate = jasmine.createSpyObj<TranslateService>('TranslateService', ['instant']);
    translate.instant.and.callFake(((key: string) => `T:${key}`) as never);
    TestBed.configureTestingModule({
      providers: [
        { provide: FetchClient, useValue: { fetch: fetchSpy } },
        { provide: SharedService, useValue: shared },
        { provide: AlertService, useValue: alert },
        { provide: TranslateService, useValue: translate },
        { provide: RealtimeSubjectService, useValue: {} }
      ]
    });
    service = TestBed.inject(MappingService);
    shared.reloadMappings.calls.reset(); // the constructor triggers the initial load
  });

  describe('operations', () => {
    it('delegates activation, debug and sample-mapping requests to runOperation', async () => {
      shared.runOperation.and.resolveTo(res({}) as never);
      await service.changeActivationMapping({ id: '1', active: true });
      await service.changeDebuggingMapping({ id: '1', debug: false });
      await service.addSampleMappings({ direction: 'INBOUND' });
      expect(shared.runOperation.calls.allArgs()).toEqual([
        [{ operation: Operation.ACTIVATE_MAPPING, parameter: { id: '1', active: true } }],
        [{ operation: Operation.DEBUG_MAPPING, parameter: { id: '1', debug: false } }],
        [{ operation: Operation.ADD_SAMPLE_MAPPINGS, parameter: { direction: 'INBOUND' } }]
      ]);
    });
  });

  describe('read', () => {
    it('getMapping fetches by id and throws the status text on failure', async () => {
      fetchSpy.and.resolveTo(res({ id: '7' }));
      expect(((await service.getMapping('7')) as unknown)).toEqual({ id: '7' });
      expect(fetchSpy.calls.mostRecent().args[0]).toBe(`${M}/7`);

      fetchSpy.and.resolveTo(res({}, 404, 'Not Found'));
      await expectAsync(service.getMapping('7')).toBeRejectedWithError('Not Found');
    });

    it('getMappings filters by direction when given', async () => {
      fetchSpy.and.resolveTo(res([]));
      await service.getMappings(Direction.OUTBOUND);
      expect(fetchSpy.calls.mostRecent().args[0]).toBe(`${M}?direction=OUTBOUND`);
      await service.getMappings(undefined);
      expect(fetchSpy.calls.mostRecent().args[0]).toBe(M);
    });

    it('getMappings throws on failure', async () => {
      fetchSpy.and.resolveTo(res({}, 500, 'Server Error'));
      await expectAsync(service.getMappings(Direction.INBOUND)).toBeRejectedWithError('Server Error');
    });
  });

  describe('deleteMapping', () => {
    it('sends a DELETE, reloads the given direction only and returns the response text', async () => {
      fetchSpy.and.resolveTo(res('deleted'));
      expect(await service.deleteMapping('5', Direction.INBOUND)).toBe('deleted');
      expect(fetchSpy.calls.mostRecent().args).toEqual([
        `${M}/5`,
        { headers: { 'content-type': 'application/json' }, method: 'DELETE' }
      ]);
      expect(shared.reloadMappings).toHaveBeenCalledOnceWith(Direction.INBOUND);
    });

    it('reloads both directions when none is given', async () => {
      fetchSpy.and.resolveTo(res('ok'));
      await service.deleteMapping('5');
      expect(shared.reloadMappings).toHaveBeenCalledOnceWith(undefined);
    });

    it('does not reload when the delete fails', async () => {
      fetchSpy.and.resolveTo(res('', 403, 'Forbidden'));
      await expectAsync(service.deleteMapping('5')).toBeRejectedWithError('Forbidden');
      expect(shared.reloadMappings).not.toHaveBeenCalled();
    });
  });

  describe('validateMapping / createMapping', () => {
    const mapping = { id: 'x', direction: Direction.OUTBOUND, name: 'n' } as Mapping;

    it('validateMapping POSTs the mapping and returns the result', async () => {
      fetchSpy.and.resolveTo(res({ valid: true }));
      expect((await service.validateMapping(mapping)) as unknown).toEqual({ valid: true });
      const [url, init] = fetchSpy.calls.mostRecent().args;
      expect(url).toBe(`${M}/validate`);
      expect(init.method).toBe('POST');
      expect(JSON.parse(init.body)).toEqual(mapping as never);
    });

    it('validateMapping joins translated backend error codes into the message', async () => {
      fetchSpy.and.resolveTo(res({ errors: ['Some_Unknown_Code', 'Other_Code'] }, 422));
      await expectAsync(service.validateMapping(mapping)).toBeRejectedWithError('Some Unknown Code; Other Code');
    });

    it('validateMapping falls back to the translated generic message for an unparsable body', async () => {
      fetchSpy.and.resolveTo(res(undefined, 500));
      await expectAsync(service.validateMapping(mapping)).toBeRejectedWithError('T:Could not validate mapping');
    });

    it('createMapping returns the created mapping and reloads its direction', async () => {
      fetchSpy.and.resolveTo(res({ id: 'new' }));
      expect(((await service.createMapping(mapping)) as unknown)).toEqual({ id: 'new' });
      expect(shared.reloadMappings).toHaveBeenCalledOnceWith(Direction.OUTBOUND);
    });

    it('createMapping throws a MappingValidationError carrying the backend codes, without reloading', async () => {
      fetchSpy.and.resolveTo(res({ message: 'bad', errors: ['Code_A'] }, 422));
      const error = await service.createMapping(mapping).catch(e => e);
      expect(error).toEqual(jasmine.any(MappingValidationError));
      expect((error as MappingValidationError).errors).toEqual(['Code_A']);
      expect(shared.reloadMappings).not.toHaveBeenCalled();
    });

    it('createMapping throws a plain Error with the body message when there are no codes', async () => {
      fetchSpy.and.resolveTo(res({ message: 'plain failure' }, 500));
      const error = await service.createMapping(mapping).catch(e => e);
      expect(error).not.toEqual(jasmine.any(MappingValidationError));
      expect((error as Error).message).toBe('plain failure');
    });
  });

  describe('drafts', () => {
    it('getDraft returns null for 204, the draft for 200, and throws otherwise', async () => {
      fetchSpy.and.resolveTo(res(undefined, 204));
      expect(await service.getDraft('1')).toBeNull();
      expect(fetchSpy.calls.mostRecent().args[0]).toBe(`${M}/1/draft`);

      fetchSpy.and.resolveTo(res({ id: '1' }));
      expect(((await service.getDraft('1')) as unknown)).toEqual({ id: '1' });

      fetchSpy.and.resolveTo(res({}, 500, 'Boom'));
      await expectAsync(service.getDraft('1')).toBeRejectedWithError('Boom');
    });

    it('saveDraft PUTs the mapping and reports a concurrent modification on 409', async () => {
      fetchSpy.and.resolveTo(res({ id: '1' }));
      await service.saveDraft('1', { id: '1' } as Mapping);
      expect(fetchSpy.calls.mostRecent().args[1].method).toBe('PUT');

      fetchSpy.and.resolveTo(res({}, 409, 'Conflict'));
      await expectAsync(service.saveDraft('1', { id: '1' } as Mapping)).toBeRejectedWithError(
        'The draft was modified concurrently. Please reload before saving.'
      );
    });

    it('saveDraft surfaces validation codes as MappingValidationError', async () => {
      fetchSpy.and.resolveTo(res({ errors: ['X_Y'] }, 422, 'Unprocessable'));
      const error = await service.saveDraft('1', {} as Mapping).catch(e => e);
      expect(error).toEqual(jasmine.any(MappingValidationError));
    });

    it('deleteDraft accepts 204 and prefers the body message on errors', async () => {
      fetchSpy.and.resolveTo(res(undefined, 204));
      await expectAsync(service.deleteDraft('1')).toBeResolved();

      fetchSpy.and.resolveTo(res({ message: 'locked' }, 423, 'Locked'));
      await expectAsync(service.deleteDraft('1')).toBeRejectedWithError('locked');

      fetchSpy.and.resolveTo(res(undefined, 500, 'Server Error'));
      await expectAsync(service.deleteDraft('1')).toBeRejectedWithError('Server Error');
    });

    it('publishDraft sends version and optional note, and evicts the versions cache', async () => {
      fetchSpy.and.resolveTo(res([{ version: '1.0.0' }]));
      await service.getVersions('1');
      fetchSpy.calls.reset();

      fetchSpy.and.resolveTo(res({ version: '1.1.0' }));
      await service.publishDraft('1', '1.1.0', 'a note');
      expect(fetchSpy.calls.mostRecent().args[0]).toBe(`${M}/1/publish?version=1.1.0&note=a+note`);

      await service.publishDraft('1', '1.2.0');
      expect(fetchSpy.calls.mostRecent().args[0]).toBe(`${M}/1/publish?version=1.2.0`);

      fetchSpy.calls.reset();
      fetchSpy.and.resolveTo(res([]));
      await service.getVersions('1');
      expect(fetchSpy).toHaveBeenCalledTimes(1);
    });

    it('publishDraft keeps the cache when publishing fails', async () => {
      fetchSpy.and.resolveTo(res([{ version: '1.0.0' }]));
      await service.getVersions('1');
      fetchSpy.and.resolveTo(res({ errors: ['E_1'] }, 422));
      await expectAsync(service.publishDraft('1', '2.0.0')).toBeRejected();
      fetchSpy.calls.reset();
      await service.getVersions('1');
      expect(fetchSpy).not.toHaveBeenCalled();
    });
  });

  describe('versions', () => {
    it('getVersions caches per mapping until cleared', async () => {
      fetchSpy.and.resolveTo(res([{ version: '1.0.0' }]));
      const first = await service.getVersions('1');
      const second = await service.getVersions('1');
      expect(second).toBe(first);
      expect(fetchSpy).toHaveBeenCalledTimes(1);

      await service.getVersions('2');
      expect(fetchSpy).toHaveBeenCalledTimes(2);

      service.clearVersionsCache('1');
      await service.getVersions('1');
      expect(fetchSpy).toHaveBeenCalledTimes(3);

      service.clearVersionsCache();
      await service.getVersions('2');
      expect(fetchSpy).toHaveBeenCalledTimes(4);
    });

    it('getVersions does not cache a failed request', async () => {
      fetchSpy.and.resolveTo(res({}, 500, 'Boom'));
      await expectAsync(service.getVersions('1')).toBeRejectedWithError('Boom');
      fetchSpy.and.resolveTo(res([]));
      await expectAsync(service.getVersions('1')).toBeResolvedTo([]);
    });

    it('encodes version and note in the URL', async () => {
      fetchSpy.and.resolveTo(res({}));
      await service.getVersion('1', '1.0.0+b 1');
      expect(fetchSpy.calls.mostRecent().args[0]).toBe(`${M}/1/version/1.0.0%2Bb%201`);

      await service.updateVersionNote('1', '1.0.0', 'a&b');
      const [url, init] = fetchSpy.calls.mostRecent().args;
      expect(url).toBe(`${M}/1/version/1.0.0?note=a%26b`);
      expect(init.method).toBe('PATCH');
    });

    it('getVersionCounts adds the direction query only when given', async () => {
      fetchSpy.and.resolveTo(res([]));
      await service.getVersionCounts(Direction.INBOUND);
      expect(fetchSpy.calls.mostRecent().args[0]).toBe(`${M}/version-counts?direction=INBOUND`);
      await service.getVersionCounts();
      expect(fetchSpy.calls.mostRecent().args[0]).toBe(`${M}/version-counts`);
    });

    it('deleteVersion throws the body message on failure and evicts the cache on success', async () => {
      fetchSpy.and.resolveTo(res({ message: 'active version' }, 409, 'Conflict'));
      await expectAsync(service.deleteVersion('1', '1.0.0')).toBeRejectedWithError('active version');

      fetchSpy.and.resolveTo(res(undefined, 204));
      await service.deleteVersion('1', '1.0.0');
      fetchSpy.calls.reset();
      fetchSpy.and.resolveTo(res([]));
      await service.getVersions('1');
      expect(fetchSpy).toHaveBeenCalledTimes(1);
    });

    describe('activateVersion', () => {
      it('activates with the version parameter and evicts the cache', async () => {
        shared.runOperation.and.resolveTo(res({}) as never);
        await service.activateVersion('1', '2.0.0');
        expect(shared.runOperation).toHaveBeenCalledOnceWith({
          operation: Operation.ACTIVATE_MAPPING,
          parameter: { id: '1', active: true, version: '2.0.0' }
        });
      });

      it('throws the backend message for a failed activation', async () => {
        shared.runOperation.and.resolveTo(res({ message: 'unknown version' }, 404, 'Not Found') as never);
        await expectAsync(service.activateVersion('1', '9')).toBeRejectedWithError('unknown version');
      });

      it('lists failing connectors for a 400 whose body is a connector-to-error map', async () => {
        shared.runOperation.and.resolveTo(res({ c1: 'unreachable', c2: 'refused' }, 400) as never);
        await expectAsync(service.activateVersion('1', '2')).toBeRejectedWithError(
          'Could not update subscriptions on connector(s): unreachable, refused'
        );
      });

      it('falls back to the status text when the error body is unreadable', async () => {
        shared.runOperation.and.resolveTo(res(undefined, 500, 'Server Error') as never);
        await expectAsync(service.activateVersion('1', '2')).toBeRejectedWithError('Server Error');
      });

      it('keeps the versions cache when the activation fails', async () => {
        fetchSpy.and.resolveTo(res([]));
        await service.getVersions('1');
        shared.runOperation.and.resolveTo(res({ message: 'x' }, 400) as never);
        await expectAsync(service.activateVersion('1', '2')).toBeRejected();
        fetchSpy.calls.reset();
        await service.getVersions('1');
        expect(fetchSpy).not.toHaveBeenCalled();
      });
    });
  });

  describe('deployment map', () => {
    it('getEffectiveDeploymentMap returns the keyed map and uses the body message on failure', async () => {
      fetchSpy.and.resolveTo(res({ a: { connectors: [] } }));
      expect((await service.getEffectiveDeploymentMap()) as unknown).toEqual({ a: { connectors: [] } });

      fetchSpy.and.resolveTo(res({ message: 'no agent' }, 500, 'Server Error'));
      await expectAsync(service.getEffectiveDeploymentMap()).toBeRejectedWithError('no agent');
    });

    it('falls back to the status text, then to a generic message', async () => {
      fetchSpy.and.resolveTo(res(undefined, 502, 'Bad Gateway'));
      await expectAsync(service.getEffectiveDeploymentMap()).toBeRejectedWithError('Bad Gateway');
      fetchSpy.and.resolveTo(res(undefined, 502, ''));
      await expectAsync(service.getEffectiveDeploymentMap()).toBeRejectedWithError('Request failed (502)');
    });

    it('getDefinedDeploymentMapEntry wraps the connector list with the identifier', async () => {
      fetchSpy.and.resolveTo(res(['c1', 'c2']));
      expect(await service.getDefinedDeploymentMapEntry('m1')).toEqual({ identifier: 'm1', connectors: ['c1', 'c2'] });
      expect(fetchSpy.calls.mostRecent().args[0]).toBe(`${BASE_URL}/${PATH_DEPLOYMENT_DEFINED_ENDPOINT}/m1`);
    });

    it('updateDefinedDeploymentMapEntry PUTs the connector array, defaulting to []', async () => {
      fetchSpy.and.resolveTo(res('ok'));
      await service.updateDefinedDeploymentMapEntry({ identifier: 'm1', connectors: ['c1'] });
      expect(fetchSpy.calls.mostRecent().args[1].body).toBe('["c1"]');
      await service.updateDefinedDeploymentMapEntry({ identifier: 'm1' } as never);
      expect(fetchSpy.calls.mostRecent().args[1].body).toBe('[]');
      expect(fetchSpy.calls.mostRecent().args[1].method).toBe('PUT');
    });

    it('updateDefinedDeploymentMapEntry surfaces the backend message (e.g. unknown connector)', async () => {
      fetchSpy.and.resolveTo(res({ message: 'Unknown connector identifier(s): [x]' }, 400, 'Bad Request'));
      await expectAsync(
        service.updateDefinedDeploymentMapEntry({ identifier: 'm1', connectors: ['x'] })
      ).toBeRejectedWithError('Unknown connector identifier(s): [x]');
    });
  });

  describe('enriched mapping streams', () => {
    function stubLoad(mappings: unknown[], deployment: Record<string, unknown>) {
      fetchSpy.and.callFake((url: string) =>
        Promise.resolve(url.includes('deployment') ? res(deployment) : res(mappings))
      );
    }

    it('refreshMappings reloads inbound for inbound and outbound for everything else', () => {
      service.refreshMappings(Direction.INBOUND);
      service.refreshMappings(Direction.OUTBOUND);
      expect(shared.reloadMappings.calls.allArgs().slice(-2)).toEqual([[Direction.INBOUND], [Direction.OUTBOUND]]);
    });

    it('joins each mapping with its effective connectors on reload', fakeAsync(() => {
      stubLoad(
        [
          { id: '1', identifier: 'i1' },
          { id: '2', identifier: 'i2' }
        ],
        { i1: { connectors: [{ identifier: 'c1' }] } }
      );
      let emitted: unknown;
      service.getMappingsObservable(Direction.INBOUND).subscribe(v => (emitted = v));
      shared.reloadInbound$.next();
      tick(0);
      expect(emitted).toEqual([
        { id: '1', mapping: { id: '1', identifier: 'i1' }, connectors: [{ identifier: 'c1' }] },
        { id: '2', mapping: { id: '2', identifier: 'i2' }, connectors: undefined }
      ] as never);
    }));

    it('keeps the inbound and outbound streams separate', () => {
      expect(service.getMappingsObservable(Direction.INBOUND)).toBe(service.mappingsInboundEnriched$);
      expect(service.getMappingsObservable(Direction.OUTBOUND)).toBe(service.mappingsOutboundEnriched$);
    });

    it('turns a load failure into an empty list plus an alert, and recovers on the next reload', fakeAsync(() => {
      spyOn(console, 'error');
      const seen: unknown[][] = [];
      service.getMappingsObservable(Direction.OUTBOUND).subscribe(v => seen.push(v));

      fetchSpy.and.resolveTo(res({}, 500, 'Server Error'));
      shared.reloadOutbound$.next();
      tick(0);
      expect(seen).toEqual([[]]);
      expect(alert.danger).toHaveBeenCalledOnceWith('T:Failed to load outbound mappings.');

      stubLoad([{ id: '1', identifier: 'i1' }], {});
      shared.reloadOutbound$.next();
      tick(0);
      expect(seen.length).toBe(2);
      expect(seen[1].length).toBe(1);
    }));

    it('reloadMappings resolves once the refreshed list arrives', fakeAsync(() => {
      stubLoad([], {});
      const sub = service.getMappingsObservable(Direction.INBOUND).subscribe();
      shared.reloadInbound$.next();
      tick(0);

      shared.reloadMappings.and.callFake(() => shared.reloadInbound$.next());
      let done = false;
      service.reloadMappings(Direction.INBOUND).then(() => (done = true));
      tick(0);
      expect(shared.reloadMappings).toHaveBeenCalledWith(Direction.INBOUND);
      expect(done).toBeTrue();
      sub.unsubscribe();
    }));

    it('reloadMappings resolves when there is no cached list yet instead of waiting out the timeout', fakeAsync(() => {
      stubLoad([], {});
      // Nobody has subscribed before, so nothing is replayed: the first emission IS the reload result.
      shared.reloadMappings.and.callFake(() => shared.reloadInbound$.next());
      let done = false;
      service.reloadMappings(Direction.INBOUND).then(() => (done = true));
      tick(0);
      expect(done).toBeTrue();
      // no pending 5 s timeout left behind
      flush();
    }));

    it('reloadMappings gives up after 5 seconds when no refreshed list arrives', fakeAsync(() => {
      stubLoad([], {});
      service.getMappingsObservable(Direction.INBOUND).subscribe();
      shared.reloadInbound$.next();
      tick(0);
      let done = false;
      service.reloadMappings(Direction.INBOUND).then(() => (done = true));
      tick(4999);
      expect(done).toBeFalse();
      tick(1);
      expect(done).toBeTrue();
    }));
  });

  describe('realtime', () => {
    let eventRt: FakeRealtime;
    let moRt: FakeRealtime;
    let eventUpdates$: Subject<{ data: Record<string, unknown> }>;
    let moUpdates$: Subject<{ data?: Record<string, unknown> }>;

    beforeEach(() => {
      eventUpdates$ = new Subject();
      moUpdates$ = new Subject();
      const fake = (updates$: Subject<unknown>): FakeRealtime => ({
        active: false,
        start: jasmine.createSpy('start'),
        stop: jasmine.createSpy('stop'),
        onAll$: jasmine.createSpy('onAll$').and.returnValue(updates$),
        reconnect$: new Subject<void>()
      });
      eventRt = fake(eventUpdates$);
      moRt = fake(moUpdates$);
      Object.assign(service as unknown as object, {
        eventRealtimeService: eventRt,
        managedObjectRealtimeService: moRt
      });
      shared.getDynamicMappingServiceAgent.and.resolveTo('agent' as never);
      shared.reloadMappings.calls.reset();
    });

    const changedEvent = () => ({
      data: { type: LoggingEventTypeMap[LoggingEventType.MAPPING_CHANGED_EVENT_TYPE].type }
    });

    it('reloads once (debounced) for a burst of mapping-changed events and ignores other events', fakeAsync(() => {
      service.startChangedMappingEvents();
      tick(0);
      expect(eventRt.start).toHaveBeenCalled();
      expect(moRt.start).toHaveBeenCalled();
      expect(eventRt.onAll$).toHaveBeenCalledWith('agent');

      eventUpdates$.next({ data: { type: 'unrelated' } });
      tick(300);
      expect(shared.reloadMappings).not.toHaveBeenCalled();

      eventUpdates$.next(changedEvent());
      tick(100);
      eventUpdates$.next(changedEvent());
      tick(199);
      expect(shared.reloadMappings).not.toHaveBeenCalled();
      tick(1);
      expect(shared.reloadMappings).toHaveBeenCalledTimes(1);
      service.stopChangedMappingEvents();
    }));

    it('reloads when the deployment map fragment actually changes, not when it repeats', fakeAsync(() => {
      service.startChangedMappingEvents();
      tick(0);

      moUpdates$.next({ data: { other: 1 } });
      moUpdates$.next({});
      tick(300);
      expect(shared.reloadMappings).not.toHaveBeenCalled();

      moUpdates$.next({ data: { [DEPLOYMENT_MAP_FRAGMENT]: { a: ['c1'] } } });
      tick(300);
      expect(shared.reloadMappings).toHaveBeenCalledTimes(1);

      moUpdates$.next({ data: { [DEPLOYMENT_MAP_FRAGMENT]: { a: ['c1'] } } });
      tick(300);
      expect(shared.reloadMappings).toHaveBeenCalledTimes(1);

      moUpdates$.next({ data: { [DEPLOYMENT_MAP_FRAGMENT]: { a: ['c1', 'c2'] } } });
      tick(300);
      expect(shared.reloadMappings).toHaveBeenCalledTimes(2);
      service.stopChangedMappingEvents();
    }));

    it('re-syncs on reconnect', fakeAsync(() => {
      service.startChangedMappingEvents();
      tick(0);
      eventRt.reconnect$.next();
      tick(200);
      expect(shared.reloadMappings).toHaveBeenCalledTimes(1);
      service.stopChangedMappingEvents();
    }));

    it('stops reacting after stopChangedMappingEvents', fakeAsync(() => {
      service.startChangedMappingEvents();
      tick(0);
      service.stopChangedMappingEvents();
      tick(0);
      expect(eventRt.stop).toHaveBeenCalled();
      expect(moRt.stop).toHaveBeenCalled();
      eventUpdates$.next(changedEvent());
      tick(300);
      expect(shared.reloadMappings).not.toHaveBeenCalled();
    }));

    it('looks up the agent only once across restarts', fakeAsync(() => {
      service.startChangedMappingEvents();
      tick(0);
      service.stopChangedMappingEvents();
      service.startChangedMappingEvents();
      tick(0);
      expect(shared.getDynamicMappingServiceAgent).toHaveBeenCalledTimes(1);
      service.stopChangedMappingEvents();
    }));

    it('setRealtimeActive starts and catches up when resuming, stops when pausing, and is a no-op if unchanged', () => {
      service.setRealtimeActive(false);
      expect(eventRt.stop).not.toHaveBeenCalled();

      service.setRealtimeActive(true);
      expect(eventRt.start).toHaveBeenCalledTimes(1);
      expect(moRt.start).toHaveBeenCalledTimes(1);
      expect(shared.reloadMappings).toHaveBeenCalledTimes(1);

      eventRt.active = true;
      service.setRealtimeActive(true);
      expect(eventRt.start).toHaveBeenCalledTimes(1);

      service.setRealtimeActive(false);
      expect(eventRt.stop).toHaveBeenCalledTimes(1);
      expect(moRt.stop).toHaveBeenCalledTimes(1);
      expect(shared.reloadMappings).toHaveBeenCalledTimes(1);
    });
  });
});
