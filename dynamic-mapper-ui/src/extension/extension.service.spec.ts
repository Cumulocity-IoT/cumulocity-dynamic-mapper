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
import { FetchClient, IManagedObject, InventoryService } from '@c8y/client';
import '../shared';
import { BASE_URL, ExtensionStatus, PATH_EXTENSION_ENDPOINT, PROCESSOR_EXTENSION_TYPE } from '../shared';
import { ExtensionInUseError, ExtensionService } from './extension.service';

const BASE = `${BASE_URL}/${PATH_EXTENSION_ENDPOINT}`;

function res(body: unknown, status = 200, statusText = ''): Response {
  return {
    ok: status >= 200 && status < 300,
    status,
    statusText,
    json: () => (body === undefined ? Promise.reject(new SyntaxError('no body')) : Promise.resolve(body))
  } as unknown as Response;
}

/** Records what the service does to an XMLHttpRequest and lets the test drive its events. */
class FakeXhr {
  static last: FakeXhr;
  readyState = 4;
  status = 0;
  responseText = '';
  method = '';
  url = '';
  headers: Record<string, string> = {};
  body: FormData;
  aborted = false;
  listeners: Record<string, () => void> = {};
  uploadListeners: Record<string, (e: ProgressEvent) => void> = {};
  upload = {
    addEventListener: (name: string, fn: (e: ProgressEvent) => void) => (this.uploadListeners[name] = fn)
  };
  constructor() {
    FakeXhr.last = this;
  }
  open(method: string, url: string) {
    this.method = method;
    this.url = url;
  }
  setRequestHeader(key: string, value: string) {
    this.headers[key] = value;
  }
  addEventListener(name: string, fn: () => void) {
    this.listeners[name] = fn;
  }
  send(body: FormData) {
    this.body = body;
  }
  abort() {
    this.aborted = true;
  }
  finish(status: number, responseText = '') {
    this.status = status;
    this.responseText = responseText;
    this.listeners['loadend']();
  }
}

/** Awaits a promise that must reject and returns the rejection. */
async function rejection(promise: Promise<unknown>): Promise<Error & { mappings?: unknown }> {
  try {
    await promise;
  } catch (e) {
    return e as Error;
  }
  throw new Error('expected the promise to reject');
}

describe('ExtensionService', () => {
  let service: ExtensionService;
  let fetchSpy: jasmine.Spy;
  let getFetchOptions: jasmine.Spy;
  let inventory: jasmine.SpyObj<InventoryService>;

  beforeEach(() => {
    spyOn(console, 'error');
    spyOn(console, 'warn');
    fetchSpy = jasmine.createSpy('fetch');
    getFetchOptions = jasmine.createSpy('getFetchOptions').and.returnValue({
      headers: { Authorization: 'Bearer t', 'Content-Type': 'application/json' }
    });
    inventory = jasmine.createSpyObj<InventoryService>('InventoryService', ['detail', 'list']);
    TestBed.configureTestingModule({
      providers: [
        { provide: FetchClient, useValue: { fetch: fetchSpy, getFetchOptions } },
        { provide: InventoryService, useValue: inventory }
      ]
    });
    service = TestBed.inject(ExtensionService);
  });

  describe('getProcessorExtensions', () => {
    it('returns the backend map keyed by extension name', async () => {
      fetchSpy.and.resolveTo(res({ a: { name: 'a' }, b: { name: 'b' } }));

      const result = await service.getProcessorExtensions();

      expect([...result.keys()]).toEqual(['a', 'b']);
      expect(result.get('b')).toEqual({ name: 'b' } as never);
      const [url, init] = fetchSpy.calls.mostRecent().args;
      expect(url).toBe(BASE);
      expect(init.method).toBe('GET');
    });

    it('returns an empty map for an empty body', async () => {
      fetchSpy.and.resolveTo(res(null));
      expect((await service.getProcessorExtensions()).size).toBe(0);
    });

    it('wraps an HTTP failure in a descriptive error', async () => {
      fetchSpy.and.resolveTo(res({}, 502, 'Bad Gateway'));
      await expectAsync(service.getProcessorExtensions()).toBeRejectedWithError(
        'Failed to load processor extensions: HTTP 502: Bad Gateway'
      );
    });
  });

  describe('getProcessorExtension', () => {
    it('encodes the name into the path and returns the parsed body', async () => {
      fetchSpy.and.resolveTo(res({ name: 'my ext' }));

      expect(await service.getProcessorExtension('my ext')).toEqual({ name: 'my ext' } as never);
      expect(fetchSpy.calls.mostRecent().args[0]).toBe(`${BASE}/my%20ext`);
    });

    it('rejects a blank name without calling the backend', async () => {
      await expectAsync(service.getProcessorExtension('  ')).toBeRejectedWithError('Extension name is required');
      expect(fetchSpy).not.toHaveBeenCalled();
    });

    it('propagates an HTTP failure', async () => {
      fetchSpy.and.resolveTo(res({}, 404, 'Not Found'));
      await expectAsync(service.getProcessorExtension('x')).toBeRejectedWithError('HTTP 404: Not Found');
    });
  });

  describe('deleteProcessorExtension', () => {
    const app = { name: 'ext 1' } as unknown as IManagedObject;

    it('sends a DELETE by encoded name', async () => {
      fetchSpy.and.resolveTo(res({}));

      await service.deleteProcessorExtension(app);

      const [url, init] = fetchSpy.calls.mostRecent().args;
      expect(url).toBe(`${BASE}/ext%201`);
      expect(init.method).toBe('DELETE');
    });

    it('adds force=true when forced', async () => {
      fetchSpy.and.resolveTo(res({}));
      await service.deleteProcessorExtension(app, true);
      expect(fetchSpy.calls.mostRecent().args[0]).toBe(`${BASE}/ext%201?force=true`);
    });

    it('rejects an extension without a name', async () => {
      await expectAsync(service.deleteProcessorExtension({} as unknown as IManagedObject)).toBeRejectedWithError(
        'Invalid extension: missing name'
      );
      expect(fetchSpy).not.toHaveBeenCalled();
    });

    it('raises ExtensionInUseError with the using mappings on 409', async () => {
      const mappings = [{ name: 'm', identifier: 'id', direction: 'INBOUND' }];
      fetchSpy.and.resolveTo(res({ message: 'in use', mappings }, 409));

      const error = await rejection(service.deleteProcessorExtension(app));

      expect(error instanceof ExtensionInUseError).toBeTrue();
      expect(error.message).toBe('in use');
      expect(error.mappings).toEqual(mappings);
      expect(error.name).toBe('ExtensionInUseError');
    });

    it('defaults to no mappings when the 409 body names none', async () => {
      fetchSpy.and.resolveTo(res({ error: 'busy' }, 409));
      const error = await rejection(service.deleteProcessorExtension(app));
      expect(error.message).toBe('busy');
      expect(error.mappings).toEqual([]);
    });

    it('uses the backend message for other failures and a plain Error', async () => {
      fetchSpy.and.resolveTo(res({ message: 'cannot delete built-in' }, 400));

      const error = await rejection(service.deleteProcessorExtension(app));

      expect(error instanceof ExtensionInUseError).toBeFalse();
      expect(error.message).toBe('cannot delete built-in');
    });

    it('falls back to the HTTP status when the error body is not JSON', async () => {
      fetchSpy.and.resolveTo(res(undefined, 500, 'Server Error'));
      await expectAsync(service.deleteProcessorExtension(app)).toBeRejectedWithError('HTTP 500: Server Error');
    });
  });

  describe('getEnrichedProcessorExtensions', () => {
    const loadedEntry = { loaded: ExtensionStatus.COMPLETE, message: 'ok', external: true, extensionEntries: { e1: { name: 'e1' } } };

    it('merges backend status into the inventory objects', done => {
      inventory.list.and.resolveTo({
        data: [{ id: '1', name: 'loadedExt' }, { id: '2', name: 'unknownExt' }, { id: '3' }]
      } as never);
      fetchSpy.and.resolveTo(res({ loadedExt: loadedEntry }));

      service.getEnrichedProcessorExtensions().subscribe(result => {
        expect(result).toEqual([
          {
            id: '1',
            name: 'loadedExt',
            loaded: ExtensionStatus.COMPLETE,
            message: 'ok',
            external: true,
            extensionEntries: [{ name: 'e1' }]
          },
          { id: '2', name: 'unknownExt', loaded: ExtensionStatus.UNKNOWN },
          { id: '3', loaded: ExtensionStatus.UNKNOWN }
        ] as never);
        expect(inventory.list).toHaveBeenCalledWith({
          pageSize: 100,
          withTotalPages: true,
          fragmentType: PROCESSOR_EXTENSION_TYPE
        });
        done();
      });
    });

    it('reads a single inventory object when an id is given', done => {
      inventory.detail.and.resolveTo({ data: { id: '9', name: 'single' } } as never);
      fetchSpy.and.resolveTo(res({}));

      service.getEnrichedProcessorExtensions('9').subscribe(result => {
        expect(inventory.detail).toHaveBeenCalledWith('9');
        expect(inventory.list).not.toHaveBeenCalled();
        expect(result).toEqual([{ id: '9', name: 'single', loaded: ExtensionStatus.UNKNOWN }] as never);
        done();
      });
    });

    it('treats a missing inventory list as empty', done => {
      inventory.list.and.resolveTo({ data: undefined } as never);
      fetchSpy.and.resolveTo(res({}));
      service.getEnrichedProcessorExtensions().subscribe(result => {
        expect(result).toEqual([]);
        done();
      });
    });

    it('fails with a wrapped error when the inventory lookup fails', done => {
      inventory.list.and.rejectWith(new Error('inventory down'));
      fetchSpy.and.resolveTo(res({}));
      service.getEnrichedProcessorExtensions().subscribe({
        error: (e: Error) => {
          expect(e.message).toBe('Failed to load extensions: inventory down');
          done();
        }
      });
    });
  });

  describe('uploadProcessorExtensionWithProgress$', () => {
    const file = new File(['jar'], 'ext.jar');
    let OriginalXhr: typeof XMLHttpRequest;

    beforeEach(() => {
      OriginalXhr = window.XMLHttpRequest;
      (window as unknown as { XMLHttpRequest: unknown }).XMLHttpRequest = FakeXhr;
    });
    afterEach(() => {
      window.XMLHttpRequest = OriginalXhr;
    });

    it('POSTs multipart form data with auth headers but without a forced content type', () => {
      service.uploadProcessorExtensionWithProgress$(file, { name: 'custom', overwrite: true }).subscribe();
      const xhr = FakeXhr.last;

      expect(xhr.method).toBe('POST');
      expect(xhr.url).toBe(`/${BASE}`);
      expect(xhr.headers).toEqual({ Authorization: 'Bearer t', accept: 'application/json' });
      expect(xhr.body.get('name')).toBe('custom');
      expect(xhr.body.get('overwrite')).toBe('true');
      expect((xhr.body.get('file') as File).name).toBe('ext.jar');
    });

    it('omits the name and sends overwrite=false by default', () => {
      service.uploadProcessorExtensionWithProgress$(file).subscribe();
      expect(FakeXhr.last.body.has('name')).toBeFalse();
      expect(FakeXhr.last.body.get('overwrite')).toBe('false');
    });

    it('emits upload progress as a percentage', () => {
      const events: { percentage: number; totalBytes: number; bufferedBytes: number }[] = [];
      service.uploadProcessorExtensionWithProgress$(file).subscribe(p => events.push(p as never));

      FakeXhr.last.uploadListeners['progress']({ loaded: 25, total: 100 } as ProgressEvent);
      FakeXhr.last.uploadListeners['progress']({ loaded: 5, total: 0 } as ProgressEvent);

      expect(events.map(e => e.percentage)).toEqual([25, 0]);
      expect(events[0].totalBytes).toBe(100);
      expect(events[0].bufferedBytes).toBe(25);
    });

    it('completes on 200 and 201', () => {
      for (const status of [200, 201]) {
        const completed = jasmine.createSpy('complete');
        service.uploadProcessorExtensionWithProgress$(file).subscribe({ complete: completed });
        FakeXhr.last.finish(status);
        expect(completed).withContext(`status ${status}`).toHaveBeenCalled();
      }
    });

    it('errors with the backend error body when the upload is rejected', () => {
      const errors: unknown[] = [];
      service.uploadProcessorExtensionWithProgress$(file).subscribe({ error: e => errors.push(e) });

      FakeXhr.last.finish(400, JSON.stringify({ message: 'bad jar' }));

      expect(errors).toEqual([{ data: { message: 'bad jar' } }]);
    });

    it('errors with a plain string when there is no parsable response', () => {
      const errors: unknown[] = [];
      service.uploadProcessorExtensionWithProgress$(file).subscribe({ error: e => errors.push(e) });

      FakeXhr.last.finish(0, 'not json');

      expect(errors).toEqual(['Could not upload file.']);
    });

    it('ignores loadend before the request is done', () => {
      const next = jasmine.createSpy('error');
      service.uploadProcessorExtensionWithProgress$(file).subscribe({ error: next, complete: next });
      FakeXhr.last.readyState = 2;
      FakeXhr.last.finish(500);
      expect(next).not.toHaveBeenCalled();
    });

    it('aborts the upload on unsubscribe', () => {
      const subscription = service.uploadProcessorExtensionWithProgress$(file).subscribe();
      subscription.unsubscribe();
      expect(FakeXhr.last.aborted).toBeTrue();
    });
  });
});
