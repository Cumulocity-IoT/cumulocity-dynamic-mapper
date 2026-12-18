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

import { ApplicationRef, NgZone } from '@angular/core';
import { TestBed } from '@angular/core/testing';
import { AlertService } from '@c8y/ngx-components';
import { TranslateService } from '@ngx-translate/core';
import '../../index';
import { ConnectorConfigurationService } from '../../service/connector-configuration.service';
import { ConnectorConfiguration, ConnectorType } from '../connector.model';
import { ImportConnectorsComponent } from './import-connectors.component';

function fileOf(content: string): File {
  return new File([content], 'connectors.json', { type: 'application/json' });
}

function response(ok: boolean, status = 201, body?: unknown, statusText = ''): Response {
  return {
    ok,
    status,
    statusText,
    json: () => (body === undefined ? Promise.reject(new SyntaxError('empty')) : Promise.resolve(body))
  } as unknown as Response;
}

describe('ImportConnectorsComponent', () => {
  let service: jasmine.SpyObj<ConnectorConfigurationService>;
  let alert: jasmine.SpyObj<AlertService>;
  let appRef: jasmine.SpyObj<ApplicationRef>;
  let component: ImportConnectorsComponent;

  const mqtt = (name: string, properties: Record<string, unknown> = {}) =>
    ({ name, connectorType: ConnectorType.MQTT, enabled: true, properties }) as unknown as ConnectorConfiguration;

  beforeEach(() => {
    service = jasmine.createSpyObj<ConnectorConfigurationService>('ConnectorConfigurationService', [
      'createConfiguration',
      'refreshConfigurations'
    ]);
    service.createConfiguration.and.resolveTo(response(true) as never);
    alert = jasmine.createSpyObj<AlertService>('AlertService', ['warning', 'success']);
    appRef = jasmine.createSpyObj<ApplicationRef>('ApplicationRef', ['tick']);
    const translate = {
      // Interpolates {{name}} so the assertions see the final text
      instant: (key: string, params?: Record<string, unknown>) =>
        key.replace(/\{\{(\w+)\}\}/g, (_m, k) => String(params?.[k]))
    };
    TestBed.configureTestingModule({ providers: [{ provide: TranslateService, useValue: translate }] });
    component = TestBed.runInInjectionContext(
      () => new ImportConnectorsComponent(service, alert, new NgZone({ enableLongStackTrace: false }), appRef)
    );
  });

  describe('successful import', () => {
    it('creates each connector disabled with a fresh identifier and refreshes once', async () => {
      const a = mqtt('A');
      const b = mqtt('B');
      b.identifier = 'old';

      await component.onFile(fileOf(JSON.stringify([a, b])));

      const sent = service.createConfiguration.calls.allArgs().map(args => args[0]);
      expect(sent.map(c => c.name)).toEqual(['A', 'B']);
      expect(sent.every(c => c.enabled === false)).toBeTrue();
      expect(sent[1].identifier).not.toBe('old');
      expect(service.createConfiguration.calls.allArgs().every(args => args[1] === true)).toBeTrue();
      expect(service.refreshConfigurations).toHaveBeenCalledTimes(1);
      expect(alert.success).toHaveBeenCalledWith('Imported 2 connector(s) successfully.');
      expect(component.isAppCreated).toBeTrue();
      expect(component.isLoading).toBeFalse();
      expect(component.errorMessage).toBeNull();
      expect(component.progress$.value).toBe(100);
      expect(appRef.tick).toHaveBeenCalled();
    });

    it('reports progress per imported connector', async () => {
      const seen: number[] = [];
      component.progress$.subscribe(p => seen.push(p));

      await component.onFile(fileOf(JSON.stringify([mqtt('A'), mqtt('B'), mqtt('C'), mqtt('D')])));

      expect(seen).toEqual([null, 0, 25, 50, 75, 100, 100]);
    });

    it('warns that connectors were disabled when secrets were exported masked', async () => {
      await component.onFile(fileOf(JSON.stringify([mqtt('A', { password: '****' })])));

      expect(alert.warning).toHaveBeenCalledTimes(1);
      expect((alert.warning.calls.mostRecent().args[0] as string)).toContain('were disabled because sensitive properties');
    });

    it('does not warn about secrets when none are masked', async () => {
      await component.onFile(fileOf(JSON.stringify([mqtt('A', { password: 'real' })])));
      expect(alert.warning).not.toHaveBeenCalled();
    });
  });

  describe('HTTP connectors', () => {
    it('skips them and tells the user how many', async () => {
      const http = { name: 'H', connectorType: ConnectorType.HTTP, properties: {} } as unknown as ConnectorConfiguration;

      await component.onFile(fileOf(JSON.stringify([http, mqtt('A'), http])));

      expect(service.createConfiguration).toHaveBeenCalledTimes(1);
      expect(alert.warning).toHaveBeenCalledWith(
        'Skipped 2 HTTP connector(s): the HTTP connector is created automatically and cannot be imported.'
      );
      expect(component.isAppCreated).toBeTrue();
    });

    it('warns "nothing to import" when only HTTP connectors are in the file', async () => {
      const http = { name: 'H', connectorType: ConnectorType.HTTP } as unknown as ConnectorConfiguration;

      await component.onFile(fileOf(JSON.stringify([http])));

      expect(service.createConfiguration).not.toHaveBeenCalled();
      expect(service.refreshConfigurations).not.toHaveBeenCalled();
      expect(alert.warning.calls.allArgs().map(a => a[0])).toEqual([
        'No connectors found to import.',
        'Skipped 1 HTTP connector(s): the HTTP connector is created automatically and cannot be imported.'
      ]);
      expect(component.isAppCreated).toBeFalse();
    });
  });

  describe('failures', () => {
    it('counts a rejected POST as failed with the backend message, and stays on the drop view', async () => {
      service.createConfiguration.and.resolveTo(response(false, 400, { message: 'duplicate name' }) as never);

      await component.onFile(fileOf(JSON.stringify([mqtt('A')])));

      expect(component.errorMessage).toBe('Failed to import connectors: A (HTTP 400: duplicate name)');
      expect(service.refreshConfigurations).not.toHaveBeenCalled();
      expect(component.isAppCreated).toBeFalse();
      expect(alert.success).not.toHaveBeenCalled();
    });

    it('falls back to the status text, then to the bare status, when the error body has no message', async () => {
      service.createConfiguration.and.returnValues(
        Promise.resolve(response(false, 502, undefined, 'Bad Gateway') as never),
        Promise.resolve(response(false, 500, undefined, '') as never)
      );

      await component.onFile(fileOf(JSON.stringify([mqtt('A'), mqtt('B')])));

      expect(component.errorMessage).toBe(
        'Failed to import connectors: A (HTTP 502: Bad Gateway); B (HTTP 500)'
      );
    });

    it('names a connector without a name by its position', async () => {
      service.createConfiguration.and.rejectWith(new Error('boom'));
      const unnamed = { connectorType: ConnectorType.MQTT, properties: {} };

      await component.onFile(fileOf(JSON.stringify([unnamed])));

      expect(component.errorMessage).toBe('Failed to import connectors: #1 (boom)');
    });

    it('reports a partial import, refreshes the grid and keeps the error visible', async () => {
      service.createConfiguration.and.returnValues(
        Promise.resolve(response(true) as never),
        Promise.resolve(response(false, 409, { error: 'exists' }) as never)
      );

      await component.onFile(fileOf(JSON.stringify([mqtt('A'), mqtt('B')])));

      expect(component.errorMessage).toBe('Import completed: 1 succeeded, 1 failed: B (HTTP 409: exists)');
      expect(service.refreshConfigurations).toHaveBeenCalledTimes(1);
      expect(component.isAppCreated).toBeFalse();
    });

    it('rejects a file that is not valid JSON', async () => {
      await component.onFile(fileOf('{not json'));

      expect(component.errorMessage).toMatch(/^Import failed: /);
      expect(service.createConfiguration).not.toHaveBeenCalled();
      expect(component.isLoading).toBeFalse();
      expect(component.isAppCreated).toBeFalse();
    });

    it('rejects JSON that is not an array', async () => {
      await component.onFile(fileOf('{"name":"A"}'));

      expect(component.errorMessage).toBe(
        'Import failed: The import file must contain a JSON array of connector configurations.'
      );
    });

    it('clears a previous error when a new file is processed', async () => {
      await component.onFile(fileOf('nope'));
      expect(component.errorMessage).not.toBeNull();

      await component.onFile(fileOf(JSON.stringify([mqtt('A')])));

      expect(component.errorMessage).toBeNull();
    });
  });

  describe('drop event', () => {
    it('imports the first dropped file', async () => {
      await component.onFileDroppedEvent([{ file: fileOf(JSON.stringify([mqtt('A')])) }]);
      expect(service.createConfiguration).toHaveBeenCalledTimes(1);
    });

    it('ignores an empty drop', async () => {
      await component.onFileDroppedEvent([]);
      await component.onFileDroppedEvent(undefined);
      expect(service.createConfiguration).not.toHaveBeenCalled();
    });

    it('surfaces an unreadable dropped entry as an in-dialog error', async () => {
      await component.onFileDroppedEvent([{ file: undefined }]);
      // onFile catches its own errors, so a missing file surfaces as an in-dialog error, not a warning
      expect(component.errorMessage).toMatch(/^Import failed: /);
    });
  });

  describe('closing', () => {
    it('onDismiss emits false and completes', () => {
      const emitted: boolean[] = [];
      let completed = false;
      component.closeSubject.subscribe({ next: v => emitted.push(v), complete: () => (completed = true) });

      component.onDismiss();

      expect(emitted).toEqual([false]);
      expect(completed).toBeTrue();
    });

    it('onDone emits true and completes', () => {
      const emitted: boolean[] = [];
      let completed = false;
      component.closeSubject.subscribe({ next: v => emitted.push(v), complete: () => (completed = true) });

      component.onDone();

      expect(emitted).toEqual([true]);
      expect(completed).toBeTrue();
    });

    it('completes both streams on destroy so a backdrop dismiss does not leak subscribers', () => {
      let progressDone = false;
      let closeDone = false;
      component.progress$.subscribe({ complete: () => (progressDone = true) });
      component.closeSubject.subscribe({ complete: () => (closeDone = true) });

      component.ngOnDestroy();

      expect(progressDone).toBeTrue();
      expect(closeDone).toBeTrue();
    });
  });
});
