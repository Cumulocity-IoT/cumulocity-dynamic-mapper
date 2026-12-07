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
import { FetchClient } from '@c8y/client';
import { BASE_URL, PATH_RELATION_ENDPOINT, SharedService } from '../../shared';
import { SubscriptionStatus } from '../../shared/mapping/notification-subscription.model';
import { ClientRelationError, ClientRelationService } from './client-relation.service';

const BASE = `${BASE_URL}/${PATH_RELATION_ENDPOINT}`;

function res(body: unknown, status = 200, statusText = ''): Response {
  return {
    ok: status >= 200 && status < 300,
    status,
    statusText,
    json: () => Promise.resolve(body)
  } as unknown as Response;
}

/** Awaits a promise that must reject and returns the rejection as a ClientRelationError. */
async function rejection(promise: Promise<unknown>): Promise<ClientRelationError> {
  try {
    await promise;
  } catch (e) {
    return e as ClientRelationError;
  }
  throw new Error('expected the promise to reject');
}

describe('ClientRelationService', () => {
  let service: ClientRelationService;
  let fetchSpy: jasmine.Spy;
  let shared: jasmine.SpyObj<SharedService>;

  beforeEach(() => {
    fetchSpy = jasmine.createSpy('fetch');
    shared = jasmine.createSpyObj<SharedService>('SharedService', ['getFeatures']);
    shared.getFeatures.and.resolveTo({ outputMappingEnabled: true } as never);
    TestBed.configureTestingModule({
      providers: [
        { provide: FetchClient, useValue: { fetch: fetchSpy } },
        { provide: SharedService, useValue: shared }
      ]
    });
    service = TestBed.inject(ClientRelationService);
  });

  describe('reads', () => {
    it('getAllClients GETs the clients list', async () => {
      fetchSpy.and.resolveTo(res({ clients: ['a', 'b'] }));

      expect(await service.getAllClients()).toEqual({ clients: ['a', 'b'] });

      const [url, init] = fetchSpy.calls.mostRecent().args;
      expect(url).toBe(`${BASE}/clients`);
      expect(init.method).toBe('GET');
    });

    it('getAllClientRelations GETs the relation list', async () => {
      fetchSpy.and.resolveTo(res({ relations: [{ id: '1', client: 'c' }] }));

      expect(await service.getAllClientRelations()).toEqual({ relations: [{ id: '1', client: 'c' }] });
      expect(fetchSpy.calls.mostRecent().args[0]).toBe(`${BASE}/client`);
    });

    it('getDevicesForClient puts the client id into the path', async () => {
      fetchSpy.and.resolveTo(res({ devices: ['d1'] }));

      expect(await service.getDevicesForClient('client-7')).toEqual({ devices: ['d1'] });
      expect(fetchSpy.calls.mostRecent().args[0]).toBe(`${BASE}/client/client-7/devices`);
    });

    it('returns null without calling the backend when outbound mapping is disabled', async () => {
      shared.getFeatures.and.resolveTo({ outputMappingEnabled: false } as never);

      expect(await service.getAllClients()).toBeNull();
      expect(await service.getAllClientRelations()).toBeNull();
      expect(await service.getDevicesForClient('c')).toBeNull();
      expect(await service.deleteAllClientRelations()).toBeNull();
      expect(await service.deleteClientRelationForDevice('d')).toBeNull();
      expect(fetchSpy).not.toHaveBeenCalled();
    });
  });

  describe('writes', () => {
    it('deleteAllClientRelations sends DELETE to /relations', async () => {
      fetchSpy.and.resolveTo(res({ deleted: 3 }));

      expect(await service.deleteAllClientRelations()).toEqual({ deleted: 3 });
      const [url, init] = fetchSpy.calls.mostRecent().args;
      expect(url).toBe(`${BASE}/relations`);
      expect(init.method).toBe('DELETE');
    });

    it('deleteClientRelationForDevice accepts a plain id or an identified object', async () => {
      fetchSpy.and.resolveTo(res({}));

      await service.deleteClientRelationForDevice('dev-1');
      expect(fetchSpy.calls.mostRecent().args[0]).toBe(`${BASE}/device/dev-1`);
      await service.deleteClientRelationForDevice({ id: 'dev-2' });
      expect(fetchSpy.calls.mostRecent().args[0]).toBe(`${BASE}/device/dev-2`);
      expect(fetchSpy.calls.mostRecent().args[1].method).toBe('DELETE');
    });

    it('addOrUpdateClientRelations PUTs the device ids as a JSON array', async () => {
      fetchSpy.and.resolveTo(res({ ok: true }));

      await service.addOrUpdateClientRelations('c1', ['d1', 'd2']);

      const [url, init] = fetchSpy.calls.mostRecent().args;
      expect(url).toBe(`${BASE}/client/c1`);
      expect(init.method).toBe('PUT');
      expect(init.body).toBe('["d1","d2"]');
    });

    it('addOrUpdateClientRelations does not need the outbound feature lookup', async () => {
      fetchSpy.and.resolveTo(res({}));
      await service.addOrUpdateClientRelations('c1', []);
      expect(shared.getFeatures).not.toHaveBeenCalled();
    });
  });

  describe('error mapping', () => {
    const cases: [number, string][] = [
      [400, 'Failed to getDevicesForClient: Invalid request data'],
      [401, 'Failed to getDevicesForClient: Unauthorized access'],
      [403, 'Failed to getDevicesForClient: Insufficient permissions'],
      [404, 'Failed to getDevicesForClient: Resource not found or outbound mapping disabled'],
      [409, 'Failed to getDevicesForClient: Subscription conflict'],
      [422, 'Failed to getDevicesForClient: Validation failed'],
      [500, 'Failed to getDevicesForClient: Internal server error'],
      [503, 'Failed to getDevicesForClient: HTTP 503']
    ];
    for (const [status, message] of cases) {
      it(`maps HTTP ${status} to a readable ClientRelationError`, async () => {
        fetchSpy.and.resolveTo(res({}, status, 'x'));

        const error = await rejection(service.getDevicesForClient('c'));

        expect(error instanceof ClientRelationError).toBeTrue();
        expect(error.message).toBe(message);
        expect(error.statusCode).toBe(status);
        expect(error.name).toBe('ClientRelationError');
      });
    }

    it('keeps the message of a non-HTTP failure and has no status code', async () => {
      fetchSpy.and.rejectWith(new Error('network down'));

      const error = await rejection(service.addOrUpdateClientRelations('c', []));

      expect(error.message).toBe('Failed to addOrUpdateClientRelations: network down');
      expect(error.statusCode).toBeUndefined();
      expect((error.originalError as Error).message).toBe('network down');
    });

    it('falls back to "Unknown error" when the failure has no message', async () => {
      fetchSpy.and.callFake(() => Promise.reject({}));

      const error = await rejection(service.deleteAllClientRelations());

      expect(error.message).toBe('Failed to deleteAllClientRelations: Unknown error');
    });

    it('keeps the text of an error that mentions HTTP but has no status code', async () => {
      fetchSpy.and.rejectWith(new Error('HTTP/2 stream reset'));

      const error = await rejection(service.getAllClients());

      expect(error.message).toBe('Failed to getAllClients: HTTP/2 stream reset');
      expect(error.statusCode).toBeUndefined();
    });

    it('reports a failure of getAllClientRelations under its own name', async () => {
      fetchSpy.and.rejectWith(new Error('network down'));

      const error = await rejection(service.getAllClientRelations());

      expect(error.message).toBe('Failed to getAllClientRelations: network down');
    });
  });

  describe('createOptimisticResponse', () => {
    const request = { api: 'ALL', subscriptionName: 'S', devices: [{ id: '1' }], types: ['t'] } as never;

    it('copies the request and defaults to PENDING', () => {
      expect(service.createOptimisticResponse(request)).toEqual({
        api: 'ALL',
        subscriptionName: 'S',
        devices: [{ id: '1' }],
        types: ['t'],
        status: SubscriptionStatus.PENDING
      } as never);
    });

    it('uses the given status', () => {
      expect(service.createOptimisticResponse(request, SubscriptionStatus.ACTIVE).status).toBe(
        SubscriptionStatus.ACTIVE
      );
    });
  });
});
