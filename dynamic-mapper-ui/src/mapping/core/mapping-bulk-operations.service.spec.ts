import { fakeAsync, flushMicrotasks, TestBed, tick } from '@angular/core/testing';
import { AlertService, DataGridComponent } from '@c8y/ngx-components';
import { TranslateService } from '@ngx-translate/core';
import { BehaviorSubject, Subject } from 'rxjs';
import { Direction, Mapping, MappingEnriched } from '../../shared';
import { ConfirmationModalService } from '../../shared/service/confirmation-modal.service';
import { MappingBulkOperationsService } from './mapping-bulk-operations.service';
import { MappingService } from './mapping.service';

function enriched(id: string, name = `name-${id}`, draftDirty = false): MappingEnriched {
  return { id, mapping: { id, identifier: `ident-${id}`, name, draftDirty } as Mapping } as MappingEnriched;
}

describe('MappingBulkOperationsService', () => {
  let service: MappingBulkOperationsService;
  let mappingService: jasmine.SpyObj<MappingService>;
  let alert: jasmine.SpyObj<AlertService>;
  let confirmation: jasmine.SpyObj<ConfirmationModalService>;
  let grid: jasmine.SpyObj<DataGridComponent>;
  let setLoading: jasmine.Spy<(loading: boolean) => void>;
  let destroy$: Subject<void>;
  let mappings$: BehaviorSubject<MappingEnriched[]>;

  beforeEach(() => {
    mappingService = jasmine.createSpyObj<MappingService>('MappingService', [
      'changeActivationMapping',
      'changeDebuggingMapping',
      'deleteMapping',
      'refreshMappings',
      'getDraft'
    ]);
    mappingService.changeActivationMapping.and.resolveTo(undefined as never);
    mappingService.changeDebuggingMapping.and.resolveTo(undefined as never);
    mappingService.deleteMapping.and.resolveTo(undefined as never);
    alert = jasmine.createSpyObj<AlertService>('AlertService', ['success', 'warning', 'danger', 'info']);
    confirmation = jasmine.createSpyObj<ConfirmationModalService>('ConfirmationModalService', ['confirmDeletion', 'confirmWithToggle']);
    const translate = jasmine.createSpyObj<TranslateService>('TranslateService', ['instant']);
    translate.instant.and.callFake(((key: string, params?: Record<string, unknown>) =>
      Object.entries(params ?? {}).reduce((s, [k, v]) => s.replace(`{{${k}}}`, String(v)), key)) as never);

    TestBed.configureTestingModule({
      providers: [
        { provide: MappingService, useValue: mappingService },
        { provide: AlertService, useValue: alert },
        { provide: TranslateService, useValue: translate },
        { provide: ConfirmationModalService, useValue: confirmation }
      ]
    });
    service = TestBed.inject(MappingBulkOperationsService);
    grid = jasmine.createSpyObj<DataGridComponent>('DataGridComponent', ['setAllItemsSelected']);
    setLoading = jasmine.createSpy('setLoading');
    destroy$ = new Subject<void>();
    mappings$ = new BehaviorSubject<MappingEnriched[]>([enriched('1'), enriched('2'), enriched('3')]);
  });

  describe('activateBulk / deactivateBulk', () => {
    it('activates only the selected mappings and reports success', fakeAsync(() => {
      service.activateBulk(['1', '3'], mappings$, Direction.INBOUND, grid, destroy$, setLoading);
      flushMicrotasks();

      expect(mappingService.changeActivationMapping.calls.allArgs()).toEqual([
        [{ id: '1', active: true }],
        [{ id: '3', active: true }]
      ]);
      expect(alert.success).toHaveBeenCalledOnceWith('Activated 2 mapping(s) successfully.');
      expect(alert.warning).not.toHaveBeenCalled();
      expect(mappingService.refreshMappings).toHaveBeenCalledOnceWith(Direction.INBOUND);
      expect(grid.setAllItemsSelected).toHaveBeenCalledOnceWith(false);
    }));

    it('continues after a failure and names the failed mappings in a warning', fakeAsync(() => {
      mappingService.changeActivationMapping.and.callFake(({ id }) =>
        id === '2' ? Promise.reject(new Error('boom')) : Promise.resolve(undefined as never)
      );

      service.activateBulk(['1', '2', '3'], mappings$, Direction.OUTBOUND, grid, destroy$, setLoading);
      flushMicrotasks();

      expect(mappingService.changeActivationMapping).toHaveBeenCalledTimes(3);
      expect(alert.warning).toHaveBeenCalledOnceWith('Activated 2 mapping(s). Failed for: name-2.');
      expect(alert.success).not.toHaveBeenCalled();
      expect(mappingService.refreshMappings).toHaveBeenCalledOnceWith(Direction.OUTBOUND);
    }));

    it('lists every failing mapping name', fakeAsync(() => {
      mappingService.changeActivationMapping.and.rejectWith(new Error('x'));
      service.activateBulk(['1', '2'], mappings$, Direction.INBOUND, grid, destroy$, setLoading);
      flushMicrotasks();
      expect(alert.warning).toHaveBeenCalledOnceWith('Activated 0 mapping(s). Failed for: name-1, name-2.');
    }));

    it('does nothing to unselected ids and reports zero when no mapping matches', fakeAsync(() => {
      service.activateBulk(['nope'], mappings$, Direction.INBOUND, grid, destroy$, setLoading);
      flushMicrotasks();
      expect(mappingService.changeActivationMapping).not.toHaveBeenCalled();
      expect(alert.success).toHaveBeenCalledOnceWith('Activated 0 mapping(s) successfully.');
    }));

    it('toggles the loading state around the subscription', fakeAsync(() => {
      service.activateBulk(['1'], mappings$, Direction.INBOUND, grid, destroy$, setLoading);
      flushMicrotasks();
      expect(setLoading.calls.allArgs()).toEqual([[true], [false]]);
    }));

    it('shows a danger alert when the enriched list cannot be processed', fakeAsync(() => {
      mappings$.next(null as never);
      service.activateBulk(['1'], mappings$, Direction.INBOUND, grid, destroy$, setLoading);
      flushMicrotasks();
      expect(alert.danger).toHaveBeenCalledWith('Failed to activate mappings', jasmine.any(TypeError));
    }));

    it('deactivates with active=false and its own messages', fakeAsync(() => {
      service.deactivateBulk(['2'], mappings$, Direction.INBOUND, grid, destroy$, setLoading);
      flushMicrotasks();
      expect(mappingService.changeActivationMapping).toHaveBeenCalledOnceWith({ id: '2', active: false });
      expect(alert.success).toHaveBeenCalledOnceWith('Deactivated 1 mapping(s) successfully.');
    }));

    it('reports deactivate failures as a warning', fakeAsync(() => {
      mappingService.changeActivationMapping.and.rejectWith(new Error('x'));
      service.deactivateBulk(['2'], mappings$, Direction.INBOUND, grid, destroy$, setLoading);
      flushMicrotasks();
      expect(alert.warning).toHaveBeenCalledOnceWith('Deactivated 0 mapping(s). Failed for: name-2.');
    }));
  });

  describe('debugBulk', () => {
    it('enables debug and uses the enable message', fakeAsync(() => {
      service.debugBulk(['1', '2'], true, mappings$, Direction.INBOUND, grid, destroy$, setLoading);
      flushMicrotasks();
      expect(mappingService.changeDebuggingMapping.calls.allArgs()).toEqual([
        [{ id: '1', debug: true }],
        [{ id: '2', debug: true }]
      ]);
      expect(alert.success).toHaveBeenCalledOnceWith('Enabled debug for 2 mapping(s) successfully.');
    }));

    it('disables debug and uses the disable message', fakeAsync(() => {
      service.debugBulk(['1'], false, mappings$, Direction.INBOUND, grid, destroy$, setLoading);
      flushMicrotasks();
      expect(mappingService.changeDebuggingMapping).toHaveBeenCalledOnceWith({ id: '1', debug: false });
      expect(alert.success).toHaveBeenCalledOnceWith('Disabled debug for 1 mapping(s) successfully.');
    }));

    it('warns with the failed names on partial failure', fakeAsync(() => {
      mappingService.changeDebuggingMapping.and.callFake(({ id }) =>
        id === '1' ? Promise.reject(new Error('x')) : Promise.resolve(undefined as never)
      );
      service.debugBulk(['1', '2'], true, mappings$, Direction.INBOUND, grid, destroy$, setLoading);
      flushMicrotasks();
      expect(alert.warning).toHaveBeenCalledOnceWith('Enabled debug for 1 mapping(s). Failed for: name-1.');
      expect(mappingService.refreshMappings).toHaveBeenCalledOnceWith(Direction.INBOUND);
    }));
  });

  describe('deleteBulkWithConfirmation', () => {
    it('does nothing when the user cancels', async () => {
      confirmation.confirmDeletion.and.resolveTo(false);
      await service.deleteBulkWithConfirmation(['1'], mappings$, Direction.INBOUND, grid, destroy$, setLoading);
      expect(mappingService.deleteMapping).not.toHaveBeenCalled();
      expect(setLoading).not.toHaveBeenCalled();
      expect(grid.setAllItemsSelected).not.toHaveBeenCalled();
    });

    it('asks for confirmation of a plural mapping deletion', async () => {
      confirmation.confirmDeletion.and.resolveTo(false);
      await service.deleteBulkWithConfirmation(['1'], mappings$, Direction.INBOUND, grid, destroy$, setLoading);
      expect(confirmation.confirmDeletion).toHaveBeenCalledOnceWith('mapping', true);
    });

    it('deletes the selected mappings with their direction and does not refresh separately', async () => {
      confirmation.confirmDeletion.and.resolveTo(true);
      await service.deleteBulkWithConfirmation(['1', '2'], mappings$, Direction.OUTBOUND, grid, destroy$, setLoading);
      await Promise.resolve();
      await Promise.resolve();
      await Promise.resolve();

      expect(mappingService.deleteMapping.calls.allArgs()).toEqual([
        ['1', Direction.OUTBOUND],
        ['2', Direction.OUTBOUND]
      ]);
      expect(alert.success).toHaveBeenCalledOnceWith('Deleted 2 mapping(s) successfully.');
      expect(mappingService.refreshMappings).not.toHaveBeenCalled();
      expect(grid.setAllItemsSelected).toHaveBeenCalledOnceWith(false);
    });

    it('keeps deleting after a failure and warns with the failed names', async () => {
      confirmation.confirmDeletion.and.resolveTo(true);
      mappingService.deleteMapping.and.callFake(id =>
        id === '1' ? Promise.reject(new Error('x')) : Promise.resolve(undefined as never)
      );
      await service.deleteBulkWithConfirmation(['1', '2'], mappings$, Direction.INBOUND, grid, destroy$, setLoading);
      await Promise.resolve();
      await Promise.resolve();
      await Promise.resolve();
      expect(mappingService.deleteMapping).toHaveBeenCalledTimes(2);
      expect(alert.warning).toHaveBeenCalledOnceWith('Deleted 1 mapping(s). Failed for: name-1.');
    });
  });

  describe('loading state spans the whole operation', () => {
    /** A promise the test resolves by hand, to hold the per-mapping request open. */
    function deferred() {
      let resolve!: () => void;
      let reject!: (e: unknown) => void;
      const promise = new Promise<never>((res, rej) => {
        resolve = () => res(undefined as never);
        reject = rej;
      });
      return { promise, resolve, reject };
    }

    it('activateBulk keeps loading on until the activation request has finished', fakeAsync(() => {
      const request = deferred();
      mappingService.changeActivationMapping.and.returnValue(request.promise);

      service.activateBulk(['1'], mappings$, Direction.INBOUND, grid, destroy$, setLoading);
      flushMicrotasks();
      expect(mappingService.changeActivationMapping).toHaveBeenCalled();
      expect(setLoading.calls.allArgs()).toEqual([[true]]); // request still pending: not done yet

      request.resolve();
      flushMicrotasks();
      expect(setLoading.calls.allArgs()).toEqual([[true], [false]]);
    }));

    it('deactivateBulk keeps loading on until the request has finished', fakeAsync(() => {
      const request = deferred();
      mappingService.changeActivationMapping.and.returnValue(request.promise);

      service.deactivateBulk(['2'], mappings$, Direction.INBOUND, grid, destroy$, setLoading);
      flushMicrotasks();
      expect(setLoading.calls.allArgs()).toEqual([[true]]);

      request.resolve();
      flushMicrotasks();
      expect(setLoading.calls.allArgs()).toEqual([[true], [false]]);
    }));

    it('debugBulk keeps loading on until the request has finished', fakeAsync(() => {
      const request = deferred();
      mappingService.changeDebuggingMapping.and.returnValue(request.promise);

      service.debugBulk(['1'], true, mappings$, Direction.INBOUND, grid, destroy$, setLoading);
      flushMicrotasks();
      expect(setLoading.calls.allArgs()).toEqual([[true]]);

      request.resolve();
      flushMicrotasks();
      expect(setLoading.calls.allArgs()).toEqual([[true], [false]]);
    }));

    it('deleteBulkWithConfirmation keeps loading on until the delete request has finished', async () => {
      confirmation.confirmDeletion.and.resolveTo(true);
      const request = deferred();
      mappingService.deleteMapping.and.returnValue(request.promise);

      await service.deleteBulkWithConfirmation(['1'], mappings$, Direction.INBOUND, grid, destroy$, setLoading);
      await Promise.resolve();
      expect(mappingService.deleteMapping).toHaveBeenCalled();
      expect(setLoading.calls.allArgs()).toEqual([[true]]);

      request.resolve();
      await Promise.resolve();
      await Promise.resolve();
      await Promise.resolve();
      expect(setLoading.calls.allArgs()).toEqual([[true], [false]]);
    });

    it('turns loading off again when every request fails', fakeAsync(() => {
      mappingService.changeActivationMapping.and.rejectWith(new Error('boom'));

      service.activateBulk(['1', '2'], mappings$, Direction.INBOUND, grid, destroy$, setLoading);
      flushMicrotasks();

      expect(alert.warning).toHaveBeenCalled();
      expect(setLoading.calls.allArgs()).toEqual([[true], [false]]);
    }));

    it('turns loading off again when the stream is torn down before it emits', () => {
      const silent = new Subject<MappingEnriched[]>() as unknown as BehaviorSubject<MappingEnriched[]>;

      service.activateBulk(['1'], silent, Direction.INBOUND, grid, destroy$, setLoading);
      expect(setLoading.calls.allArgs()).toEqual([[true]]);

      destroy$.next();
      expect(setLoading.calls.allArgs()).toEqual([[true], [false]]);
      expect(mappingService.changeActivationMapping).not.toHaveBeenCalled();
    });
  });

  describe('exportBulk', () => {
    it('downloads only the selected mappings as mappings-<DIRECTION>.json', fakeAsync(() => {
      const downloads: string[] = [];
      let blob: Blob | undefined;
      spyOn(URL, 'createObjectURL').and.callFake((b: Blob | MediaSource) => {
        blob = b as Blob;
        return 'blob:fake';
      });
      spyOn(URL, 'revokeObjectURL');
      spyOn(HTMLAnchorElement.prototype, 'dispatchEvent').and.callFake(function (this: HTMLAnchorElement) {
        downloads.push(this.download);
        return true;
      });

      service.exportBulk(['2'], mappings$, Direction.OUTBOUND, grid, destroy$, setLoading);
      tick(40000);

      expect(alert.danger).not.toHaveBeenCalled();
      expect(downloads).toEqual(['mappings-OUTBOUND.json']);
      expect(blob).toBeDefined();
      expect(grid.setAllItemsSelected).toHaveBeenCalledOnceWith(false);
      expect(setLoading.calls.allArgs()).toEqual([[true], [false]]);
    }));

    it('exports the selected mapping content', async () => {
      let blob: Blob | undefined;
      spyOn(URL, 'createObjectURL').and.callFake((b: Blob | MediaSource) => {
        blob = b as Blob;
        return 'blob:fake';
      });
      spyOn(URL, 'revokeObjectURL');
      spyOn(HTMLAnchorElement.prototype, 'dispatchEvent').and.returnValue(true);

      service.exportBulk(['2'], mappings$, Direction.INBOUND, grid, destroy$, setLoading);
      await new Promise((resolve) => setTimeout(resolve));

      expect(JSON.parse(await blob.text())).toEqual([{ name: 'name-2', draftDirty: false }]);
    });

    it('does not download anything when the user cancels the draft question', fakeAsync(() => {
      const download = spyOn(HTMLAnchorElement.prototype, 'dispatchEvent').and.returnValue(true);
      confirmation.confirmWithToggle.and.resolveTo({ confirmed: false, toggled: false });
      mappings$.next([enriched('1', 'a', true)]);

      service.exportBulk(['1'], mappings$, Direction.INBOUND, grid, destroy$, setLoading);
      tick(40000);

      expect(download).not.toHaveBeenCalled();
      expect(setLoading.calls.allArgs()).toEqual([[true], [false]]);
    }));

    it('shows a danger alert when the list cannot be processed', () => {
      mappings$.next(null as never);
      service.exportBulk(['2'], mappings$, Direction.INBOUND, grid, destroy$, setLoading);
      expect(alert.danger).toHaveBeenCalledWith('Failed to export mappings', jasmine.any(TypeError));
    });
  });

  describe('resolveForExport', () => {
    it('exports active versions without a dialog when no mapping has a draft', async () => {
      const result = await service.resolveForExport([enriched('1'), enriched('2')]);

      expect(confirmation.confirmWithToggle).not.toHaveBeenCalled();
      expect(mappingService.getDraft).not.toHaveBeenCalled();
      expect(result.map((m) => m.id)).toEqual(['1', '2']);
    });

    it('asks once for a single mapping with a draft and exports the draft when chosen', async () => {
      confirmation.confirmWithToggle.and.resolveTo({ confirmed: true, toggled: true });
      mappingService.getDraft.and.resolveTo({ id: '1', name: 'draft-name', draftDirty: true } as Mapping);

      const result = await service.resolveForExport([enriched('1', 'active-name', true)]);

      expect(confirmation.confirmWithToggle).toHaveBeenCalledTimes(1);
      expect(confirmation.confirmWithToggle.calls.mostRecent().args[0].message).toContain('active-name');
      expect(result).toEqual([{ id: '1', name: 'draft-name', draftDirty: false } as Mapping]);
    });

    it('exports the active version when the active version is chosen', async () => {
      confirmation.confirmWithToggle.and.resolveTo({ confirmed: true, toggled: false });

      const result = await service.resolveForExport([enriched('1', 'active-name', true)]);

      expect(mappingService.getDraft).not.toHaveBeenCalled();
      expect(result[0].name).toBe('active-name');
      expect(result[0].draftDirty).toBeFalse();
    });

    it('returns null and fetches nothing when the user cancels', async () => {
      confirmation.confirmWithToggle.and.resolveTo({ confirmed: false, toggled: false });

      const result = await service.resolveForExport([enriched('1', 'a', true), enriched('2')]);

      expect(result).toBeNull();
      expect(mappingService.getDraft).not.toHaveBeenCalled();
    });

    it('shows a switch that is off by default and Export / Cancel buttons', async () => {
      confirmation.confirmWithToggle.and.resolveTo({ confirmed: true, toggled: false });

      await service.resolveForExport([enriched('1', 'a', true)]);

      const cfg = confirmation.confirmWithToggle.calls.mostRecent().args[0];
      expect(cfg.toggleLabel).toBe('Export the draft instead of the active version');
      expect(cfg.labels).toEqual({ ok: 'Export', cancel: 'Cancel' });
    });

    it('asks once for many mappings and fetches drafts only for the lines that have one', async () => {
      confirmation.confirmWithToggle.and.resolveTo({ confirmed: true, toggled: true });
      mappingService.getDraft.and.callFake(async (id) => ({ id, name: `draft-${id}` } as Mapping));

      const result = await service.resolveForExport([enriched('1'), enriched('2', 'b', true), enriched('3', 'c', true)]);

      expect(confirmation.confirmWithToggle).toHaveBeenCalledTimes(1);
      expect(mappingService.getDraft.calls.allArgs()).toEqual([['2'], ['3']]);
      expect(result.map((m) => m.name)).toEqual(['name-1', 'draft-2', 'draft-3']);
      expect(result.every((m) => m.draftDirty === false)).toBeTrue();
    });

    it('falls back to the active version when the draft is gone or cannot be read', async () => {
      confirmation.confirmWithToggle.and.resolveTo({ confirmed: true, toggled: true });
      mappingService.getDraft.and.callFake(async (id) => {
        if (id === '2') return null;
        throw new Error('500');
      });

      const result = await service.resolveForExport([enriched('2', 'b', true), enriched('3', 'c', true)]);

      expect(result.map((m) => m.name)).toEqual(['b', 'c']);
      expect(alert.warning).toHaveBeenCalledOnceWith(
        'Could not read the draft of: c. Their active version was exported instead.'
      );
    });
  });
});
