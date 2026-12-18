/*
 * Copyright (c) 2022-2026 Cumulocity GmbH.
 *
 * SPDX-License-Identifier: Apache-2.0
 */

import { NO_ERRORS_SCHEMA } from '@angular/core';
import { fakeAsync, flushMicrotasks, TestBed, tick } from '@angular/core/testing';
import { ActivatedRoute, Router } from '@angular/router';
import { ActionControl, AlertService, BottomDrawerService, BuiltInActionType, BulkActionControl } from '@c8y/ngx-components';
import { TranslateService } from '@ngx-translate/core';
import { BsModalService } from 'ngx-bootstrap/modal';
import { Subject } from 'rxjs';
import { BehaviorSubject } from 'rxjs';
import {
  Direction,
  Feature,
  Mapping,
  MappingEnriched,
  MappingType,
  Operation,
  SharedService,
  TransformationType
} from '../../shared';
import { ConfirmationModalService } from '../../shared/service/confirmation-modal.service';
import { MappingValidationError } from '../../shared/mapping/mapping-validation-error';
import { ExplorerMappingHandoff, ExplorerMappingHandoffService } from '../core/explorer-mapping-handoff.service';
import { MappingBulkOperationsService } from '../core/mapping-bulk-operations.service';
import { MappingService } from '../core/mapping.service';
import { SubscriptionService } from '../core/subscription.service';
import { MappingStepperService } from '../service/mapping-stepper.service';
import { CommitEditorState, CommitResult, MappingCommitService } from '../service/mapping-commit.service';
import { MappingPublishService } from '../versions/mapping-publish.service';
import { MappingComponent } from './mapping.component';

const noop = (): void => undefined;

function enriched(id: string, over: Partial<Mapping> = {}): MappingEnriched {
  return {
    id,
    mapping: { id, identifier: `ident-${id}`, name: `n-${id}`, direction: Direction.INBOUND, ...over } as Mapping
  } as MappingEnriched;
}

describe('MappingComponent', () => {
  let mappingService: jasmine.SpyObj<MappingService>;
  let bulk: jasmine.SpyObj<MappingBulkOperationsService>;
  let alert: jasmine.SpyObj<AlertService>;
  let confirmation: jasmine.SpyObj<ConfirmationModalService>;
  let sharedService: jasmine.SpyObj<SharedService>;
  let subscriptionService: jasmine.SpyObj<SubscriptionService>;
  let commit: jasmine.SpyObj<MappingCommitService>;
  let publish: jasmine.SpyObj<MappingPublishService>;
  let drawers: jasmine.SpyObj<BottomDrawerService>;
  let modals: jasmine.SpyObj<BsModalService>;
  let router: jasmine.SpyObj<Router>;
  let handoff: ExplorerMappingHandoffService;
  let mappings$: Subject<MappingEnriched[]>;
  let updates$: Subject<MappingEnriched>;
  let feature: Partial<Feature>;
  let url: string;

  function create(): MappingComponent {
    return TestBed.createComponent(MappingComponent).componentInstance;
  }

  async function init(): Promise<MappingComponent> {
    const c = create();
    await c.ngOnInit();
    return c;
  }

  function action(c: MappingComponent, type: string): ActionControl {
    return c.actionControls.find(a => a.type === type)!;
  }
  function show(c: MappingComponent, type: string, row: MappingEnriched): boolean {
    return action(c, type).showIf!(row as never) as boolean;
  }
  function bulkAction(c: MappingComponent, type: string): BulkActionControl {
    return c.bulkActionControls.find(a => a.type === type)!;
  }

  beforeEach(() => {
    mappings$ = new Subject<MappingEnriched[]>();
    updates$ = new Subject<MappingEnriched>();
    feature = { userHasMappingAdminRole: true, userHasMappingCreateRole: false };
    url = '/mappings/inbound';

    mappingService = jasmine.createSpyObj<MappingService>('MappingService', [
      'getMappingsObservable', 'startChangedMappingEvents', 'listenToUpdateMapping', 'stopChangedMappingEvents',
      'refreshMappings', 'changeDebuggingMapping', 'deleteMapping', 'addSampleMappings', 'getDraft',
      'getDefinedDeploymentMapEntry', 'setRealtimeActive'
    ]);
    mappingService.getMappingsObservable.and.returnValue(mappings$);
    mappingService.startChangedMappingEvents.and.resolveTo(undefined as never);
    mappingService.listenToUpdateMapping.and.returnValue(updates$);
    mappingService.changeDebuggingMapping.and.resolveTo(undefined as never);
    mappingService.deleteMapping.and.resolveTo(undefined as never);
    mappingService.refreshMappings.and.resolveTo(undefined as never);
    bulk = jasmine.createSpyObj<MappingBulkOperationsService>('Bulk', [
      'activateBulk', 'deactivateBulk', 'debugBulk', 'exportBulk', 'deleteBulkWithConfirmation', 'resolveForExport'
    ]);
    bulk.resolveForExport.and.callFake(async (items) => items.map((i) => i.mapping));
    alert = jasmine.createSpyObj<AlertService>('AlertService', ['success', 'warning', 'danger', 'add']);
    confirmation = jasmine.createSpyObj<ConfirmationModalService>('Confirm', ['confirmDeletion']);
    sharedService = jasmine.createSpyObj<SharedService>('SharedService', ['runOperation']);
    subscriptionService = jasmine.createSpyObj<SubscriptionService>('SubscriptionService', ['validateSubscriptionOutbound']);
    commit = jasmine.createSpyObj<MappingCommitService>('Commit', ['commitMapping']);
    publish = jasmine.createSpyObj<MappingPublishService>('Publish', ['publishDraft']);
    drawers = jasmine.createSpyObj<BottomDrawerService>('Drawers', ['openDrawer']);
    modals = jasmine.createSpyObj<BsModalService>('Modals', ['show']);
    router = jasmine.createSpyObj<Router>('Router', ['navigate']);
    Object.defineProperty(router, 'url', { get: () => url });
    const translate = jasmine.createSpyObj<TranslateService>('Translate', ['instant']);
    translate.instant.and.callFake(((key: string, params?: Record<string, unknown>) =>
      Object.entries(params ?? {}).reduce((s, [k, v]) => s.replace(`{{${k}}}`, String(v)), key)) as never);

    TestBed.configureTestingModule({
      imports: [MappingComponent],
      providers: [
        { provide: MappingService, useValue: mappingService },
        { provide: MappingBulkOperationsService, useValue: bulk },
        { provide: AlertService, useValue: alert },
        { provide: ConfirmationModalService, useValue: confirmation },
        { provide: SharedService, useValue: sharedService },
        { provide: SubscriptionService, useValue: subscriptionService },
        { provide: MappingCommitService, useValue: commit },
        { provide: MappingPublishService, useValue: publish },
        { provide: BottomDrawerService, useValue: drawers },
        { provide: BsModalService, useValue: modals },
        { provide: TranslateService, useValue: translate },
        { provide: MappingStepperService, useValue: {} },
        { provide: Router, useValue: router },
        { provide: ActivatedRoute, useFactory: () => ({ snapshot: { data: { feature } } }) }
      ]
    });
    // CoreModule cannot be created in TestBed (NG0201); the specs only exercise the class.
    TestBed.overrideComponent(MappingComponent, {
      set: { imports: [], providers: [], schemas: [NO_ERRORS_SCHEMA], template: '<div></div>' }
    });
    handoff = TestBed.inject(ExplorerMappingHandoffService);
  });

  describe('ngOnInit', () => {
    it('derives inbound direction and title from the route and publishes mappings sorted by name', async () => {
      const c = await init();

      mappings$.next([enriched('2', { name: 'zeta' }), enriched('1', { name: 'alpha' }), enriched('3', { name: 'Mid' })]);

      expect(c.stepperConfiguration.direction).toBe(Direction.INBOUND);
      expect(c.titleMapping).toBe('Mapping inbound');
      expect(mappingService.getMappingsObservable).toHaveBeenCalledOnceWith(Direction.INBOUND);
      expect(c.mappingsEnriched$.getValue().map(m => m.mapping.name)).toEqual(['alpha', 'Mid', 'zeta']);
      expect(c.mappingsCount).toBe(3);
      expect(c.isLoading).toBeFalse();
    });

    it('derives outbound direction from the route', async () => {
      url = '/mappings/outbound';
      const c = await init();

      expect(c.stepperConfiguration.direction).toBe(Direction.OUTBOUND);
      expect(c.titleMapping).toBe('Mapping outbound');
    });

    it('sorts mappings without a name first instead of throwing', async () => {
      const c = await init();

      mappings$.next([enriched('1', { name: 'b' }), { id: '2' } as MappingEnriched]);

      expect(c.mappingsEnriched$.getValue().map(m => m.id)).toEqual(['2', '1']);
    });

    it('survives an error on the mappings stream', async () => {
      const c = await init();
      spyOn(console, 'error');

      mappings$.error(new Error('stream down'));

      expect(console.error).toHaveBeenCalledWith('Unexpected error in mappings stream:', jasmine.any(Error));
      expect(c.mappingsEnriched$.getValue()).toEqual([]);
    });

    it('navigates to the editor when a mapping update arrives from the live listener', async () => {
      await init();

      updates$.next(enriched('7'));

      expect(router.navigate).toHaveBeenCalledOnceWith(['edit', 'ident-7'], jasmine.objectContaining({}));
    });

    it('resets the loading flag even when startup fails', async () => {
      mappingService.startChangedMappingEvents.and.rejectWith(new Error('boom'));
      const c = create();

      await expectAsync(c.ngOnInit()).toBeRejectedWithError('boom');

      expect(c.isLoading).toBeFalse();
    });

    it('stops listening and the live events on destroy', async () => {
      const c = await init();

      c.ngOnDestroy();
      mappings$.next([enriched('1')]);
      updates$.next(enriched('2'));

      expect(mappingService.stopChangedMappingEvents).toHaveBeenCalledTimes(1);
      expect(c.mappingsEnriched$.getValue()).toEqual([]);
      expect(router.navigate).not.toHaveBeenCalled();
    });

    describe('Message Explorer hand-off', () => {
      function setHandoff(over: Partial<ExplorerMappingHandoff> = {}): void {
        handoff.set({
          topic: 'fridge/1',
          payload: '{"t":1}',
          mappingType: MappingType.JSON,
          transformationType: TransformationType.JSONATA,
          ...over
        });
      }

      it('opens the editor with a mapping pre-filled from the hand-off', async () => {
        setHandoff();
        const c = await init();

        expect(c.showConfigMapping).toBeTrue();
        expect(c.mappingType).toBe(MappingType.JSON);
        expect(c.mappingToUpdate.mappingTopic).toBe('fridge/1');
        expect(c.deploymentMapEntry).toEqual({ identifier: c.mappingToUpdate.identifier, connectors: [] });
        expect(handoff.consume()).toBeNull();
      });

      it('switches a raw payload with a Smart Function to ANY_PAYLOAD and flags AI generation', async () => {
        setHandoff({
          binary: true,
          transformationType: TransformationType.SMART_FUNCTION,
          generateSmartFunctionWithAI: true,
          subscriptionSuggestions: { deviceType: 'dt', groups: [] } as never
        });
        const c = await init();

        expect(c.mappingType).toBe(MappingType.ANY_PAYLOAD);
        expect(c.substitutionsAsCode).toBeTrue();
        expect(c.stepperConfiguration.triggerAIGenerationOnStart).toBeTrue();
        expect(c.stepperConfiguration.subscriptionSuggestions).toEqual({ deviceType: 'dt', groups: [] } as never);
      });

      it('keeps JSON for a text payload even with a Smart Function', async () => {
        setHandoff({ transformationType: TransformationType.SMART_FUNCTION });
        const c = await init();

        expect(c.mappingType).toBe(MappingType.JSON);
      });

      it('does not open the editor when there is no hand-off', async () => {
        const c = await init();

        expect(c.showConfigMapping).toBeFalse();
      });
    });
  });

  describe('permissions and action controls', () => {
    it('allows managing with either the admin or the create role, otherwise not', async () => {
      const c = await init();
      expect(c.canManageMappings).toBeTrue();

      Object.assign(feature, { userHasMappingAdminRole: false, userHasMappingCreateRole: true });
      c.feature = { ...feature } as Feature;
      expect(c.canManageMappings).toBeTrue();

      c.feature = { userHasMappingAdminRole: false, userHasMappingCreateRole: false } as Feature;
      expect(c.canManageMappings).toBeFalse();
    });

    it('offers View instead of Edit/Duplicate/Delete to read-only users', async () => {
      feature.userHasMappingAdminRole = false;
      const c = await init();
      const row = enriched('1', { active: false, debug: false, draftDirty: true });

      expect(show(c, 'VIEW', row)).toBeTrue();
      expect(show(c, BuiltInActionType.Edit, row)).toBeFalse();
      expect(show(c, 'DUPLICATE', row)).toBeFalse();
      expect(show(c, 'PUBLISH_DRAFT', row)).toBeFalse();
      expect(show(c, BuiltInActionType.Delete, row)).toBeFalse();
      expect(show(c, 'ENABLE_DEBUG', row)).toBeFalse();
      expect(show(c, 'DISABLE_DEBUG', row)).toBeFalse();
    });

    it('hides View from managers and shows Publish draft only for dirty drafts', async () => {
      const c = await init();

      expect(show(c, 'VIEW', enriched('1'))).toBeFalse();
      expect(show(c, 'PUBLISH_DRAFT', enriched('1', { draftDirty: true }))).toBeTrue();
      expect(show(c, 'PUBLISH_DRAFT', enriched('1', { draftDirty: false }))).toBeFalse();
    });

    it('allows deleting only inactive mappings', async () => {
      const c = await init();

      expect(show(c, BuiltInActionType.Delete, enriched('1', { active: false }))).toBeTrue();
      expect(show(c, BuiltInActionType.Delete, enriched('1', { active: true }))).toBeFalse();
    });

    it('offers exactly one of enable/disable debugging depending on the debug flag', async () => {
      const c = await init();
      const on = enriched('1', { debug: true });
      const off = enriched('2', { debug: false });

      expect(show(c, 'ENABLE_DEBUG', on)).toBeFalse();
      expect(show(c, 'DISABLE_DEBUG', on)).toBeTrue();
      expect(show(c, 'ENABLE_DEBUG', off)).toBeTrue();
      expect(show(c, 'DISABLE_DEBUG', off)).toBeFalse();
    });

    it('hides bulk delete as soon as an active mapping is in the selection', async () => {
      const c = await init();
      mappings$.next([enriched('1', { active: true }), enriched('2', { active: false })]);
      const del = bulkAction(c, BuiltInActionType.Delete);

      expect(del.showIf!(['2'])).toBeTrue();
      expect(del.showIf!(['1', '2'])).toBeFalse();
    });

    it('hides bulk delete from users who cannot manage mappings', async () => {
      feature.userHasMappingAdminRole = false;
      const c = await init();
      mappings$.next([enriched('2', { active: false })]);

      expect(bulkAction(c, BuiltInActionType.Delete).showIf!(['2'])).toBeFalse();
      expect(bulkAction(c, 'ACTIVATE').showIf!([])).toBeFalse();
    });
  });

  describe('row actions', () => {
    it('opens the editor route for the clicked mapping', async () => {
      const c = await init();

      c.updateMapping(enriched('9'));

      expect(router.navigate).toHaveBeenCalledOnceWith(['edit', 'ident-9'], jasmine.objectContaining({}));
    });

    it('toggles debugging to the opposite value and refreshes the list', async () => {
      const c = await init();

      await c.toggleDebugMapping(enriched('1', { debug: false }));
      await c.toggleDebugMapping(enriched('2', { debug: true }));

      expect(mappingService.changeDebuggingMapping.calls.allArgs()).toEqual([
        [{ id: '1', debug: true }],
        [{ id: '2', debug: false }]
      ]);
      expect(mappingService.refreshMappings).toHaveBeenCalledTimes(2);
    });

    it('refreshes after publishing a draft but not when publishing did not happen', async () => {
      const c = await init();
      publish.publishDraft.and.resolveTo({ published: false } as never);
      await c.publishDraft(enriched('1'));
      expect(mappingService.refreshMappings).not.toHaveBeenCalled();

      publish.publishDraft.and.resolveTo({ published: true } as never);
      await c.publishDraft(enriched('1'));
      expect(mappingService.refreshMappings).toHaveBeenCalledOnceWith(Direction.INBOUND);
    });

    describe('openVersions', () => {
      it('refreshes only when the drawer reports a change', async () => {
        const c = await init();
        const closeSubject = new Subject<boolean>();
        drawers.openDrawer.and.returnValue({ instance: { closeSubject } } as never);
        const row = enriched('1');

        c.openVersions(row);
        closeSubject.next(false);
        expect(mappingService.refreshMappings).not.toHaveBeenCalled();
        closeSubject.next(true);

        expect(mappingService.refreshMappings).toHaveBeenCalledOnceWith(Direction.INBOUND);
        expect(drawers.openDrawer.calls.mostRecent().args[1]).toEqual({
          initialState: { mapping: row.mapping, canManage: true }
        } as never);
      });
    });

    describe(BuiltInActionType.Delete, () => {
      it('deletes without asking when confirmation is off', async () => {
        const c = await init();

        const result = await c.deleteMappingWithConfirmation(enriched('1'), false);

        expect(result).toBeTrue();
        expect(confirmation.confirmDeletion).not.toHaveBeenCalled();
        expect(mappingService.deleteMapping).toHaveBeenCalledOnceWith('1', Direction.INBOUND);
        expect(alert.success).toHaveBeenCalledOnceWith('Mapping n-1 deleted successfully');
      });

      it('does nothing when the user declines', async () => {
        const c = await init();
        confirmation.confirmDeletion.and.resolveTo(false);

        const result = await c.deleteMappingWithConfirmation(enriched('1'));

        expect(result).toBeFalse();
        expect(confirmation.confirmDeletion).toHaveBeenCalledOnceWith('mapping', false);
        expect(mappingService.deleteMapping).not.toHaveBeenCalled();
      });

      it('deletes after confirmation', async () => {
        const c = await init();
        confirmation.confirmDeletion.and.resolveTo(true);

        expect(await c.deleteMappingWithConfirmation(enriched('1'), true, true)).toBeTrue();

        expect(confirmation.confirmDeletion).toHaveBeenCalledOnceWith('mapping', true);
        expect(mappingService.deleteMapping).toHaveBeenCalledTimes(1);
      });

      it('raises a danger alert with the cause when the backend refuses', async () => {
        const c = await init();
        mappingService.deleteMapping.and.rejectWith('in use');

        const result = await c.deleteMapping(enriched('1'));

        expect(result).toBeFalse();
        expect(alert.danger).toHaveBeenCalledOnceWith('Failed to delete mapping n-1:in use');
        expect(alert.success).not.toHaveBeenCalled();
      });
    });

    describe('copyMapping', () => {
      function modalReturning(choice: 'active' | 'draft' | null) {
        const closeSubject = new Subject<'active' | 'draft'>();
        modals.show.and.returnValue({ content: { closeSubject } } as never);
        return { closeSubject, choice };
      }

      it('copies the active mapping as a fresh, active "- Copy" with the same connectors', async () => {
        const c = await init();
        mappingService.getDefinedDeploymentMapEntry.and.resolveTo({ identifier: 'ident-1', connectors: ['c1'] } as never);
        const src = enriched('1', {
          name: 'Temp', mappingType: MappingType.JSON, transformationType: TransformationType.JSONATA,
          active: false, version: '4', draftDirty: false
        });

        await c.copyMapping(src);

        const copy = c.mappingToUpdate;
        expect(copy.name).toBe('Temp - Copy');
        expect(copy.versionNote).toBe('Copy from Temp');
        expect(copy.active).toBeTrue();
        expect(copy.version).toBeUndefined();
        expect(copy.identifier).not.toBe('ident-1');
        expect(copy.id).not.toBe('1');
        expect(c.deploymentMapEntry).toEqual({ identifier: copy.identifier, connectors: ['c1'] });
        expect(c.showConfigMapping).toBeTrue();
        expect(modals.show).not.toHaveBeenCalled();
        expect(src.mapping.name).toBe('Temp');
      });

      it('lets an outbound copy with connectors test-send', async () => {
        url = '/mappings/outbound';
        const c = await init();
        mappingService.getDefinedDeploymentMapEntry.and.resolveTo({ identifier: 'x', connectors: ['c1'] } as never);

        await c.copyMapping(enriched('1', {
          direction: Direction.OUTBOUND, mappingType: MappingType.JSON, transformationType: TransformationType.JSONATA
        }));

        expect(c.stepperConfiguration.allowTestSending).toBeTrue();
      });

      it('asks which version to copy when a draft exists and copies the draft', async () => {
        const c = await init();
        const { closeSubject } = modalReturning('draft');
        const draft = { ...enriched('1').mapping, name: 'Draft name', mappingType: MappingType.JSON, transformationType: TransformationType.JSONATA } as Mapping;
        mappingService.getDraft.and.resolveTo(draft);
        mappingService.getDefinedDeploymentMapEntry.and.resolveTo({ identifier: 'x', connectors: [] } as never);

        const pending = c.copyMapping(enriched('1', { draftDirty: true, version: '3', mappingType: MappingType.JSON }));
        closeSubject.next('draft');
        await pending;

        expect(modals.show.calls.mostRecent().args[1]).toEqual({
          initialState: { mappingName: 'n-1', activeVersion: '3' }
        } as never);
        expect(c.mappingToUpdate.name).toBe('Draft name - Copy');
      });

      it('copies the list entry when the draft cannot be loaded', async () => {
        const c = await init();
        const { closeSubject } = modalReturning('draft');
        mappingService.getDraft.and.resolveTo(undefined as never);
        mappingService.getDefinedDeploymentMapEntry.and.resolveTo({ identifier: 'x', connectors: [] } as never);

        const pending = c.copyMapping(enriched('1', {
          draftDirty: true, mappingType: MappingType.JSON, transformationType: TransformationType.JSONATA
        }));
        closeSubject.next('draft');
        await pending;

        expect(c.mappingToUpdate.name).toBe('n-1 - Copy');
      });

      it('does nothing when the user cancels the copy source choice', async () => {
        const c = await init();
        const { closeSubject } = modalReturning(null);

        const pending = c.copyMapping(enriched('1', { draftDirty: true }));
        closeSubject.complete();
        await pending;

        expect(c.showConfigMapping).toBeFalse();
        expect(mappingService.getDefinedDeploymentMapEntry).not.toHaveBeenCalled();
      });
    });
  });

  describe('adding mappings', () => {
    it('opens the editor with a new mapping named from the running count', async () => {
      const c = await init();
      mappings$.next([enriched('1'), enriched('2')]);
      c.mappingType = MappingType.JSON;
      c.transformationType = TransformationType.JSONATA;

      await c.addMapping();
      const first = c.mappingToUpdate.name;
      await c.addMapping();

      expect(c.showConfigMapping).toBeTrue();
      expect(c.mappingsCount).toBe(4);
      expect(c.mappingToUpdate.name).not.toBe(first);
      expect(c.deploymentMapEntry.connectors).toEqual([]);
    });

    it('applies the drawer choice and opens the editor', async () => {
      const c = await init();
      drawers.openDrawer.and.returnValue({
        instance: {
          result: Promise.resolve({
            mappingType: MappingType.JSON,
            transformationType: TransformationType.SMART_FUNCTION,
            generateSmartFunctionWithAI: true
          })
        }
      } as never);

      await c.onAddMapping();

      expect(drawers.openDrawer.calls.mostRecent().args[1]).toEqual({ initialState: { direction: Direction.INBOUND } } as never);
      expect(c.substitutionsAsCode).toBeTrue();
      expect(c.stepperConfiguration.triggerAIGenerationOnStart).toBeTrue();
      expect(c.showConfigMapping).toBeTrue();
    });

    for (const dismissed of [undefined, 'cancel']) {
      it(`does not open the editor when the drawer is dismissed with ${String(dismissed)}`, async () => {
        const c = await init();
        drawers.openDrawer.and.returnValue({ instance: { result: Promise.resolve(dismissed) } } as never);

        await c.onAddMapping();

        expect(c.showConfigMapping).toBeFalse();
      });
    }
  });

  describe('committing from the editor', () => {
    const state = { mapping: { name: 'M1' } } as CommitEditorState;

    it('shows the blocker message as a warning and keeps the editor open', async () => {
      const c = await init();
      c.showConfigMapping = true;
      commit.commitMapping.and.resolveTo({ status: 'blocked', message: 'Fix topic' } as CommitResult);

      await c.onCommitMapping(state);

      expect(alert.warning).toHaveBeenCalledOnceWith('Fix topic');
      expect(c.showConfigMapping).toBeTrue();
    });

    it('stays silent for a blocker without message', async () => {
      const c = await init();
      commit.commitMapping.and.resolveTo({ status: 'blocked' } as CommitResult);

      await c.onCommitMapping(state);

      expect(alert.warning).not.toHaveBeenCalled();
    });

    it('keeps the editor open on a failed save without a second alert', async () => {
      const c = await init();
      c.showConfigMapping = true;
      commit.commitMapping.and.resolveTo({ status: 'failed', message: 'x' } as CommitResult);

      await c.onCommitMapping(state);

      expect(c.showConfigMapping).toBeTrue();
      expect(alert.add).not.toHaveBeenCalled();
      expect(alert.danger).not.toHaveBeenCalled();
    });

    it('passes the connectors the editor opened with so unchanged deployments are not rewritten', async () => {
      const c = await init();
      c.mappingType = MappingType.JSON;
      c.transformationType = TransformationType.JSONATA;
      await c.addMapping();
      commit.commitMapping.and.resolveTo({ status: 'failed', message: 'x' } as CommitResult);

      await c.onCommitMapping(state);

      expect(commit.commitMapping.calls.mostRecent().args[0].initialDeploymentConnectors).toBe('[]');
    });

    describe('rejected by validation', () => {
      let goToSubstitution: jasmine.Spy;
      const error = { details: [{ message: 'd' }], errors: ['e'] } as unknown as MappingValidationError;

      beforeEach(() => {
        commit.commitMapping.and.resolveTo({ status: 'rejected', error } as CommitResult);
        goToSubstitution = jasmine.createSpy('goToSubstitution').and.resolveTo();
      });

      it('lists the problems and jumps to the chosen substitution', async () => {
        const c = await init();
        Object.assign(c, { mappingStepperRef: () => ({ goToSubstitution }) });
        drawers.openDrawer.and.returnValue({ instance: { result: Promise.resolve({ action: 'goto', index: 2 }) } } as never);

        await c.onCommitMapping(state);

        expect(drawers.openDrawer.calls.mostRecent().args[1]).toEqual({
          initialState: { issues: error.details, errors: error.errors, mappingName: 'M1' }
        } as never);
        expect(goToSubstitution).toHaveBeenCalledOnceWith(2);
      });

      it('does not move the stepper when the drawer is closed, and keeps the editor open', async () => {
        const c = await init();
        c.showConfigMapping = true;
        Object.assign(c, { mappingStepperRef: () => ({ goToSubstitution }) });
        drawers.openDrawer.and.returnValue({ instance: { result: Promise.resolve({ action: 'close' }) } } as never);

        await c.onCommitMapping(state);

        expect(goToSubstitution).not.toHaveBeenCalled();
        expect(c.showConfigMapping).toBeTrue();
      });
    });

    describe('saved', () => {
      it('shows a long-lived success alert and closes the editor', async () => {
        const c = await init();
        c.showConfigMapping = true;
        commit.commitMapping.and.resolveTo({ status: 'saved' } as CommitResult);

        await c.onCommitMapping(state);

        expect(alert.add).toHaveBeenCalledOnceWith(jasmine.objectContaining({ type: 'success' }));
        expect(alert.add.calls.mostRecent().args[0].text).toBe('Mapping M1 created successfully');
        expect(c.showConfigMapping).toBeFalse();
      });
    });
  });

  describe('backend operations', () => {
    it('reports success when sample mappings were created', async () => {
      const c = await init();
      mappingService.addSampleMappings.and.resolveTo({ status: 201 } as never);

      await c.onAddSampleMappings();

      expect(mappingService.addSampleMappings).toHaveBeenCalledOnceWith({ direction: Direction.INBOUND });
      expect(alert.success).toHaveBeenCalledOnceWith('Added sample mappings for INBOUND');
      expect(mappingService.refreshMappings).toHaveBeenCalledOnceWith(Direction.INBOUND);
      expect(c.isLoading).toBeFalse();
    });

    it('stays quiet for a non-201 response', async () => {
      const c = await init();
      mappingService.addSampleMappings.and.resolveTo({ status: 200 } as never);

      await c.onAddSampleMappings();

      expect(alert.success).not.toHaveBeenCalled();
      expect(mappingService.refreshMappings).not.toHaveBeenCalled();
    });

    it('alerts and clears loading when adding samples throws', async () => {
      const c = await init();
      const err = new Error('nope');
      mappingService.addSampleMappings.and.rejectWith(err);

      await c.onAddSampleMappings();

      expect(alert.danger).toHaveBeenCalledOnceWith('Failed to add sample mappings', err as never);
      expect(c.isLoading).toBeFalse();
    });

    it('reload alerts success below status 300 and failure otherwise', async () => {
      const c = await init();
      sharedService.runOperation.and.resolveTo({ status: 201 } as never);
      await c.onReload();
      expect(sharedService.runOperation).toHaveBeenCalledOnceWith({ operation: Operation.RELOAD_MAPPINGS });
      expect(alert.success).toHaveBeenCalledOnceWith('Mappings reloaded');

      sharedService.runOperation.and.resolveTo({ status: 500 } as never);
      await c.onReload();
      expect(alert.danger).toHaveBeenCalledOnceWith('Failed to activate mappings');
      expect(c.isLoading).toBeFalse();
    });

    it('clears loading when reload throws', async () => {
      const c = await init();
      sharedService.runOperation.and.rejectWith(new Error('x'));

      await expectAsync(c.onReload()).toBeRejected();

      expect(c.isLoading).toBeFalse();
    });

    it('resets the deployment cache then reloads, reporting success only if both returned 201', async () => {
      const c = await init();
      sharedService.runOperation.and.resolveTo({ status: 201 } as never);

      await c.clickedResetDeploymentMapEndpoint();

      expect(sharedService.runOperation.calls.allArgs()).toEqual([
        [{ operation: Operation.RESET_DEPLOYMENT_MAP }],
        [{ operation: Operation.RELOAD_MAPPINGS }]
      ]);
      expect(alert.success).toHaveBeenCalledOnceWith('Reset deployment cache.');
      expect(mappingService.refreshMappings).toHaveBeenCalledOnceWith(Direction.INBOUND);
    });

    it('reports a failed deployment cache reset when the second call is not 201', async () => {
      const c = await init();
      sharedService.runOperation.and.returnValues(Promise.resolve({ status: 201 } as never), Promise.resolve({ status: 500 } as never));

      await c.clickedResetDeploymentMapEndpoint();

      expect(alert.danger).toHaveBeenCalledOnceWith('Failed to reset deployment cache!');
      expect(alert.success).not.toHaveBeenCalled();
    });

    it('turns an exception during the reset into an alert with the message and clears loading', async () => {
      const c = await init();
      sharedService.runOperation.and.rejectWith(new Error('offline'));

      await c.clickedResetDeploymentMapEndpoint();

      expect(alert.danger).toHaveBeenCalledOnceWith('Failed to reset deployment cache: offline');
      expect(c.isLoading).toBeFalse();
    });

    it('refreshMappings clears loading even when the refresh throws', async () => {
      const c = await init();
      mappingService.refreshMappings.and.rejectWith(new Error('x') as never);

      await expectAsync(c.refreshMappings()).toBeRejected();

      expect(c.isLoading).toBeFalse();
    });
  });

  describe('bulk operations', () => {
    it('hands the selection, list and direction to the bulk service and wires the loading callback', async () => {
      const c = await init();

      bulkAction(c, 'DEACTIVATE').callback!(['1'], noop);
      const args = bulk.deactivateBulk.calls.mostRecent().args;
      expect(args[0]).toEqual(['1']);
      expect(args[1]).toBe(c.mappingsEnriched$);
      expect(args[2]).toBe(Direction.INBOUND);
      (args[5] as (l: boolean) => void)(true);
      expect(c.isLoading).toBeTrue();
    });

    it('revalidates outbound subscriptions after activating', async () => {
      url = '/mappings/outbound';
      const c = await init();

      bulkAction(c, 'ACTIVATE').callback!(['1'], noop);

      expect(bulk.activateBulk.calls.mostRecent().args[2]).toBe(Direction.OUTBOUND);
      expect(subscriptionService.validateSubscriptionOutbound).toHaveBeenCalledOnceWith(Direction.OUTBOUND);
    });

    it('maps the debug buttons to debugBulk(true) and debugBulk(false)', async () => {
      const c = await init();

      bulkAction(c, 'DEBUG_ENABLE').callback!(['1'], noop);
      bulkAction(c, 'DEBUG_DISABLE').callback!(['2'], noop);

      expect(bulk.debugBulk.calls.argsFor(0).slice(0, 2)).toEqual([['1'], true]);
      expect(bulk.debugBulk.calls.argsFor(1).slice(0, 2)).toEqual([['2'], false]);
    });

    it('delegates export and delete', async () => {
      const c = await init();

      bulkAction(c, 'EXPORT').callback!(['3'], noop);
      await bulkAction(c, BuiltInActionType.Delete).callback!(['4'], noop);

      expect(bulk.exportBulk.calls.mostRecent().args[0]).toEqual(['3']);
      expect(bulk.deleteBulkWithConfirmation.calls.mostRecent().args[0]).toEqual(['4']);
    });
  });

  describe('misc', () => {
    it('toggles realtime updates to the opposite of the current state', async () => {
      const c = await init();
      Object.defineProperty(mappingService, 'realtimeActive', { value: true, configurable: true });

      expect(c.realtimeActive).toBeTrue();
      c.toggleRealtime();

      expect(mappingService.setRealtimeActive).toHaveBeenCalledOnceWith(false);
    });

    it('resolves a stepper configuration for the requested direction and persistence', async () => {
      const c = await init();

      c.setStepperConfiguration(MappingType.JSON, TransformationType.JSONATA, Direction.OUTBOUND, 'create', false);

      expect(c.stepperConfiguration.direction).toBe(Direction.OUTBOUND);
    });

    it('exports all mappings once and clears loading', fakeAsync(() => {
      const c = create();
      const exportSpy = spyOn(c, 'exportMappings').and.resolveTo();
      (c as unknown as { mappingsEnriched$: BehaviorSubject<MappingEnriched[]> }).mappingsEnriched$
        .next([enriched('1'), enriched('2')]);

      c.onExportAll();
      flushMicrotasks();
      tick();

      expect(exportSpy).toHaveBeenCalledOnceWith([enriched('1').mapping, enriched('2').mapping]);
      expect(c.isLoading).toBeFalse();
    }));

    it('exports a single mapping through the draft resolution', fakeAsync(() => {
      const c = create();
      const exportSpy = spyOn(c, 'exportMappings').and.resolveTo();
      const m = enriched('1', { draftDirty: true });
      bulk.resolveForExport.and.resolveTo([{ ...m.mapping, draftDirty: false }]);

      c.exportSingle(m);
      flushMicrotasks();

      expect(bulk.resolveForExport).toHaveBeenCalledOnceWith([m]);
      expect(exportSpy).toHaveBeenCalledOnceWith([{ ...m.mapping, draftDirty: false }]);
    }));

    it('exports nothing when the user cancels the draft question', fakeAsync(() => {
      const c = create();
      const exportSpy = spyOn(c, 'exportMappings').and.resolveTo();
      bulk.resolveForExport.and.resolveTo(null);

      c.exportSingle(enriched('1', { draftDirty: true }));
      flushMicrotasks();

      expect(exportSpy).not.toHaveBeenCalled();
      expect(alert.danger).not.toHaveBeenCalled();
    }));

    it('alerts when exporting a single mapping fails', fakeAsync(() => {
      const c = create();
      const err = new Error('boom');
      bulk.resolveForExport.and.rejectWith(err);

      c.exportSingle(enriched('1'));
      flushMicrotasks();

      expect(alert.danger).toHaveBeenCalledOnceWith('Failed to export mappings', err as never);
    }));

    it('alerts when exporting all throws', fakeAsync(() => {
      const c = create();
      const err = new Error('disk');
      spyOn(c, 'exportMappings').and.callFake(() => { throw err; });

      c.onExportAll();
      flushMicrotasks();

      expect(alert.danger).toHaveBeenCalledOnceWith('Failed to export mappings', err as never);
      expect(c.isLoading).toBeFalse();
    }));

    it('imports via a modal and refreshes + hides it when the dialog closes', async () => {
      const c = await init();
      const closeSubject = new Subject<void>();
      const hide = jasmine.createSpy('hide');
      modals.show.and.returnValue({ content: { closeSubject }, hide } as never);

      await c.onImport();
      closeSubject.next();

      expect(mappingService.refreshMappings).toHaveBeenCalledOnceWith(Direction.INBOUND);
      expect(hide).toHaveBeenCalledTimes(1);
    });
  });
});
