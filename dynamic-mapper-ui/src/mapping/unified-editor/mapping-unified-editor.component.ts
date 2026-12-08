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

import {
  signal,
  ChangeDetectionStrategy,
  Component,
  inject,
  isDevMode,
  OnInit,
  ViewChild,
  ViewEncapsulation, viewChild } from '@angular/core';
import { CoreModule, TabComponent, TabsOutletComponent } from '@c8y/ngx-components';
import { GlobalContextService } from '@c8y/ngx-components/global-context';
import { BsModalService } from 'ngx-bootstrap/modal';
import { ActivatedRoute, Router, RouterLink } from '@angular/router';
import { firstValueFrom, Subscription } from 'rxjs';
import { MonitoringService } from '../../monitoring/shared/monitoring.service';
import {
  DeploymentMapEntry,
  Mapping,
  StepperConfiguration,
  TransformationType,
  MappingTypeLabels,
  MappingStatus,
  NODE2
} from '../../shared';
import { MappingService } from '../core/mapping.service';
import { MappingEditData } from '../core/mapping-edit.resolver';
import {
  StepId
} from '../../shared/mapping/stepper.model';
import {
  captureMappingContentSnapshot,
  describeMappingContentChanges,
  hasMappingContentChanged,
  isConnectorSelectionEmpty,
  MappingContentSnapshot
} from '../../shared/mapping/util';
import { gettext } from '@c8y/ngx-components/gettext';
import { ALERT_ACTION_REQUIRED_TIMEOUT, ConfirmationModalComponent, ROUTE_MAPPINGS_INBOUND, ROUTE_MAPPINGS_OUTBOUND } from '../../shared';
import { MappingValidationError } from '../../shared/mapping/mapping-validation-error';
import { buildBackendErrorMessage } from '../../shared/mapping/validation.util';
import { ConfirmsUnsavedChanges } from '../core/unsaved-changes.guard';
import { MappingValidationDrawerComponent } from '../validation/mapping-validation-drawer.component';
import { MappingStepTestingComponent } from '../step-testing/mapping-step-testing.component';
import { MappingStepperService } from '../service/mapping-stepper.service';
import {
  CommitBlocker,
  commitSuccessMessage,
  MappingCommitService,
  snapshotConnectors
} from '../service/mapping-commit.service';
import { MappingPublishService } from '../versions/mapping-publish.service';
import { SubstitutionManagementService } from '../service/substitution-management.service';
import { CommonModule } from '@angular/common';
import { MappingStepPropertiesComponent } from '../step-properties/mapping-step-properties.component';
import { MappingStepSubscriptionComponent } from '../step-subscription/mapping-step-subscription.component';
import { emptySelection, hasPendingSubscriptionChanges } from '../step-subscription/outbound-subscription-selection.model';
import { MappingConnectorComponent } from '../step-connector/mapping-connector.component';
import { MappingSubstitutionStepComponent } from '../step-transformation/mapping-substitution-step.component';
import { MappingTemplateStepComponent } from '../step-template/mapping-template-step.component';
import { BsDropdownModule } from 'ngx-bootstrap/dropdown';
import { MappingEditorBase } from '../editor-base/mapping-editor.base';
import { MappingExtensionSelectorComponent } from '../editor-base/mapping-extension-selector.component';
import { MappingCodeEditorSectionComponent } from '../editor-base/mapping-code-editor-section.component';

/** Where a blocked commit sends the user. This is the only place that knows tabs exist —
 * {@link MappingStepperService.commitMapping} reports the blocker and owns no navigation. */
const STEP_FOR_BLOCKER: Partial<Record<CommitBlocker, StepId>> = {
  [CommitBlocker.NO_CONNECTOR]: 'connector',
  [CommitBlocker.MAPPING_TOPIC]: 'general',
  [CommitBlocker.PROPERTY_FORM]: 'general',
  [CommitBlocker.EXTENSION_SELECTION]: 'templates'
};

/**
 * Unified editor component that presents all 5 mapping configuration sections as tabs
 * instead of a sequential stepper. Intended for use when editing a fully-defined mapping.
 */
@Component({
  selector: 'd11r-mapping-unified-editor',
  templateUrl: 'mapping-unified-editor.component.html',
  styleUrls: ['../../shared/mapping/mapping.style.css'],
  encapsulation: ViewEncapsulation.None,
  standalone: true,
  changeDetection: ChangeDetectionStrategy.OnPush,
  providers: [MappingStepperService, SubstitutionManagementService],
  imports: [
    CoreModule,
    CommonModule,
    RouterLink,
    TabComponent,
    TabsOutletComponent,
    BsDropdownModule,
    MappingStepPropertiesComponent,
    MappingStepSubscriptionComponent,
    MappingConnectorComponent,
    MappingSubstitutionStepComponent,
    MappingTemplateStepComponent,
    MappingStepTestingComponent,
    MappingExtensionSelectorComponent,
    MappingCodeEditorSectionComponent
  ]
})
export class MappingUnifiedEditorComponent extends MappingEditorBase implements OnInit, ConfirmsUnsavedChanges {
  /** The list this mapping belongs to: the breadcrumb's way back. */
  get listRoute(): string {
    return this.stepperConfiguration.direction === this.Direction.INBOUND ? ROUTE_MAPPINGS_INBOUND : ROUTE_MAPPINGS_OUTBOUND;
  }
  get listLabel(): string {
    return this.stepperConfiguration.direction === this.Direction.INBOUND ? gettext('Inbound') : gettext('Outbound');
  }

  /** Tab labels with a trailing `*` while the tab still misses required input. */
  connectorTabLabel(): string {
    return this.connectorSelectionEmpty() ? gettext('Connector *') : gettext('Connector');
  }

  /** True while any tab label carries a `*`; drives the hint that explains it. */
  tabsNeedInput(): boolean {
    return (
      (this.isTabVisible(this.TAB_CONNECTOR) && this.connectorSelectionEmpty()) ||
      (this.isTabVisible(this.TAB_GENERAL_SETTINGS) &&
        this.stepperConfiguration.direction === this.Direction.INBOUND &&
        !this.mapping.mappingTopic?.trim())
    );
  }

  generalSettingsTabLabel(): string {
    return this.stepperConfiguration.direction === this.Direction.INBOUND && !this.mapping.mappingTopic?.trim()
      ? gettext('General Settings *')
      : gettext('General Settings');
  }


  readonly templateStepRef = viewChild<MappingTemplateStepComponent>('templateStep');
  readonly mappingTestingStep = viewChild<MappingStepTestingComponent>('mappingTestingStep');
  // Needed to select the substitution a validation failure points at.
  readonly transformationStepRef = viewChild<MappingSubstitutionStepComponent>('transformationStep');

  private readonly mappingService = inject(MappingService);
  private readonly commitService = inject(MappingCommitService);
  private readonly publishService = inject(MappingPublishService);
  private readonly route = inject(ActivatedRoute);
  private readonly router = inject(Router);
  private readonly globalContextService = inject(GlobalContextService);
  private readonly monitoringService = inject(MonitoringService);
  private statusSubscription?: Subscription;
  private monitoringStarted = false;

  /** Runtime statistic of this mapping; undefined until the service reports one (a new mapping has none). */
  readonly mappingStatus = signal<MappingStatus | undefined>(undefined);

  /** Link to the Statistic page of this mapping's direction. */
  get statisticRoute(): string {
    const dir = this.stepperConfiguration.direction === this.Direction.INBOUND ? 'inbound' : 'outbound';
    return `/c8y-pkg-dynamic-mapper/${NODE2}/monitoring/statistic/${dir}`;
  }

  /** Read-only: the editor never starts the shared stream for a mapping that cannot have statistics yet. */
  private async startStatusWatch(): Promise<void> {
    const identifier = this.mapping?.identifier;
    if (!identifier) {
      return;
    }
    this.statusSubscription = this.monitoringService.getMappingStatus().subscribe((statuses) => {
      this.mappingStatus.set((statuses ?? []).find((st) => st.identifier === identifier));
    });
    try {
      this.monitoringStarted = true;
      await this.monitoringService.startMonitoring();
    } catch (e) {
      // The summary is a convenience: the editor works without it.
      console.warn('Mapping statistic unavailable', e);
    }
  }

  readonly MappingTypeLabels = MappingTypeLabels;

  // Exposed so the template can reference named tabs instead of magic numbers. They come from the
  // layout because the Subscription tab, outbound only, moves every later tab one place.
  get TAB_CONNECTOR(): number { return this.layout.connector; }
  get TAB_GENERAL_SETTINGS(): number { return this.layout.general; }
  get TAB_SUBSCRIPTION(): number { return this.layout.subscription; }
  get TAB_SELECT_TEMPLATES(): number { return this.layout.templates; }
  get TAB_DEFINE_TRANSFORMATION(): number { return this.layout.transformation; }
  get TAB_TEST_MAPPING(): number { return this.layout.testing; }

  protected get substitutionStepIndex(): number { return this.layout.transformation; }

  // Snapshots for change detection — set once at load time
  private initialContentSnapshot: MappingContentSnapshot = { mappingJson: '', sourceTemplateJson: '', targetTemplateJson: '', mappingCode: '' };
  /**
   * The connector selection as last saved. A signal, because `connectorsUnsaved` is bound to the testing
   * step and this is re-baselined after a save, which happens after an await and outside any event.
   */
  private readonly initialDeploymentConnectorsState = signal('');
  private get initialDeploymentConnectors(): string { return this.initialDeploymentConnectorsState(); }
  private set initialDeploymentConnectors(value: string) { this.initialDeploymentConnectorsState.set(value); }

  /** The connector selection differs from the saved deployment. A Live Test publishes to the saved one. */
  get connectorsUnsaved(): boolean {
    return snapshotConnectors(this.deploymentMapEntry) !== this.initialDeploymentConnectors;
  }

  async ngOnInit(): Promise<void> {
    // Hide auto-refresh button – this is an editor page, not a live-data view
    this.globalContextService.register('mapping-unified-editor', { showAutoRefresh: false, showTimeContext: false });

    // Load mapping data resolved by the route
    const editData: MappingEditData = this.route.snapshot.data['mappingEdit'];
    this.mapping = editData.mapping;
    this.stepperConfiguration = editData.stepperConfiguration;
    this.deploymentMapEntry = editData.deploymentMapEntry;
    this.initialDeploymentConnectors = snapshotConnectors(this.deploymentMapEntry);

    // For EXTENSION_JAVA the transformation is configured in the templates tab
    this.currentStepIndex = this.mapping.transformationType === TransformationType.EXTENSION_JAVA
      ? this.TAB_GENERAL_SETTINGS
      : this.TAB_DEFINE_TRANSFORMATION;

    const init = await this.initSession();

    // For the unified editor, expand existing templates upfront since mapping is fully defined
    await this.initializeTemplates();

    this.schemaSource = init.schemaSource;
    this.schemaTarget = init.schemaTarget;
  }

  private async initializeTemplates(): Promise<void> {
    // Load extensions needed for the template display
    this.extensions = await this.stepperService.loadExtensions(this.mapping);
    this.updateExtensionItems();

    // Load filter model – handled by MappingTemplateStepComponent on init
    // when filterFormly changes; no action needed here.

    this.seedMappingCode();

    // Expand existing templates (mapping is fully defined)
    const templates = this.stepperService.expandExistingTemplates(
      this.mapping,
      this.stepperConfiguration.direction,
      this.stepperConfiguration.allowTemplateExpansion
    );
    this.sourceTemplate = templates.sourceTemplate;
    this.targetTemplate = templates.targetTemplate;
    this.templatesInitialized = true;
    // The code editor section and the extension selects render from this state; the form patch below
    // needs them to exist.
    await this.whenRendered();

    // Snapshot initial state so we can distinguish connector-only changes from content changes
    this.initialContentSnapshot = captureMappingContentSnapshot(
      this.mapping,
      this.sourceTemplate,
      this.targetTemplate,
      this.mappingCode
    );

    // Re-patch form values for extension selects if extension is selected
    if (this.mapping?.extension?.extensionName) {
      // Not left to handleGeneralSettingsTab(): the editor can open on a tab that never runs it.
      if (this.mapping.extension.parameter) this.hasExtensionParameter = true;
      const extensionName = this.mapping.extension.extensionName;
      this.updateMapping(draft => this.stepperService.selectExtensionName(extensionName, this.extensions, draft));
      this.patchExtensionFormValues();
    }

    // Validate substitutions with initial tab index
    this.refreshSubstitutionValidity();

    void this.startStatusWatch();
  }

  override ngOnDestroy(): void {
    this.globalContextService.unregister('mapping-unified-editor');
    this.statusSubscription?.unsubscribe();
    if (this.monitoringStarted) {
      this.monitoringService.stopMonitoring();
    }
    super.ngOnDestroy();
  }

  /**
   * Returns true if the tab at the given index should be visible.
   * Tabs between advanceFromStepToEndStep (exclusive) and the last tab (exclusive) are hidden.
   * The last tab (Testing) is always visible.
   */
  isTabVisible(tabIndex: number): boolean {
    // The configuration numbers the sections without the outbound-only Subscription tab.
    const skip = this.layout.fromBase(this.stepperConfiguration?.advanceFromStepToEndStep);
    if (skip == null) return true;
    return tabIndex <= skip || tabIndex === this.TAB_TEST_MAPPING;
  }

  /**
   * Handles tab selection. Syncs templates when leaving the Templates tab,
   * and triggers appropriate handlers for the newly selected tab.
   */
  // Serialized (see enqueueTransition): onTabSelected() does real awaited work per tab, and a tab UI
  // invites fast back-and-forth clicking — arguably more than the linear stepper does.
  async onTabSelected(newIndex: number): Promise<void> {
    return this.enqueueTransition(() => this.handleTabSelected(newIndex));
  }

  private async handleTabSelected(newIndex: number): Promise<void> {
    // Sync template changes when leaving the Templates tab
    if (this.currentStepIndex === this.TAB_SELECT_TEMPLATES) {
      this.updateTemplatesInEditors();
    }

    this.currentStepIndex = newIndex;

    this.refreshSubstitutionValidity();

    switch (this.layout.idAt(newIndex)) {
      case 'general':
        await this.handleGeneralSettingsTab();
        break;
      case 'templates':
        await this.handleSelectTemplatesTab();
        break;
      case 'transformation':
        this.enterTransformation();
        break;
      case 'testing':
        this.enterTesting();
        break;
    }
  }

  private async handleGeneralSettingsTab(): Promise<void> {
    await this.reloadExtensions();
  }

  private async handleSelectTemplatesTab(): Promise<void> {
    if (this.mapping.filterMapping) {
      await this.templateStepRef()?.updateFilterExpressionResult(this.mapping.filterMapping);
    }

    // Do NOT re-derive mappingCode from mapping.code here: mapping.code is only
    // updated at save time, so this would clobber any in-progress code edits made
    // on the Transformation tab. Seeding already happened once in initializeTemplates().

    this.restoreExtensionSelection();
  }

  /** The split button's main action: the last choice from its dropdown. */
  saveAndActivate = false;

  get saveButtonText(): string {
    return this.saveAndActivate ? gettext('Save & Activate') : gettext('Save');
  }

  /** Only blockers the user cannot fix from inside the editor disable Save; see the template. */
  get saveDisabled(): boolean {
    return (!this.feature?.userHasMappingAdminRole && !this.feature?.userHasMappingCreateRole)
      || !!this.stepperConfiguration.readOnly
      || this.filterInventoryInvalid;
  }

  /**
   * The inventory filter is evaluated while the user types, and the General settings step flags the
   * field when the expression is invalid or does not return a boolean. That flag lives in the form,
   * which outlives the step when the user switches tabs, so Save stays disabled until it is fixed.
   */
  readonly filterInventorySaveHint = gettext('Saving is disabled: the inventory filter must return a boolean result.');

  get filterInventoryInvalid(): boolean {
    return this.filterInventoryBlocked;
  }

  /**
   * @param activateAfterSave "Save & Activate": after the draft is saved, publish it as a version
   *   and activate it. Saving alone only writes the draft, so the running mapping is unchanged.
   */
  async onCommitButton(activateAfterSave = false): Promise<void> {
    // Sync any pending template edits before saving
    this.updateTemplatesInEditors();

    // commitMapping writes the templates and code into the mapping it is given; run it on a draft.
    const result = await this.withMappingDraft(draft => this.commitService.commitMapping({
      mapping: draft,
      deploymentMapEntry: this.deploymentMapEntry,
      initialDeploymentConnectors: this.initialDeploymentConnectors,
      stepperConfiguration: this.stepperConfiguration,
      sourceTemplate: this.sourceTemplate,
      targetTemplate: this.targetTemplate,
      mappingCode: this.mappingCode,
      initialContentSnapshot: this.initialContentSnapshot,
      subscriptionSelection: this.subscriptionSelection,
      forms: {
        propertyFormly: this.propertyFormly,
        templateForm: this.templateForm,
        validateExtensionSelection:
          this.stepperViewModel.showExtensionSelectorsSource || this.stepperViewModel.showExtensionSelectorsTarget
      }
    }));

    if (result.status === 'blocked') {
      if (result.message) this.raiseAlert({ type: 'warning', text: result.message });
      const blockedStep = STEP_FOR_BLOCKER[result.blocker];
      const tab = blockedStep ? this.layout.indexOf(blockedStep) : undefined;
      // Through the normal transition (not a bare currentStepIndex assignment) so currentStepIndex
      // and the per-tab setup stay consistent — same reasoning as showValidationIssues().
      if (tab !== undefined && tab >= 0) await this.onTabSelected(tab);
      return;
    }

    if (result.status === 'rejected') {
      // A validation rejection is actionable — show the problems in a drawer and offer to jump to
      // the offending substitution. Returning here keeps the editor open, so the edits survive.
      await this.showValidationIssues(result.error);
      return;
    }

    if (result.status === 'failed') {
      return; // the alert has already been raised
    }

    const alert = commitSuccessMessage(result, this.mapping.name, this.stepperConfiguration.persistence, this.translateService);
    // add() rather than success(): success() leaves the timeout unset, and Cumulocity then
    // auto-dismisses a detail-less success alert after 3s — too short to read an instruction.
    // Skipped for Save & Activate: its "publish and activate" instruction is carried out below.
    if (alert && !(activateAfterSave && !result.deploymentFailed)) this.alertService.add({ text: alert.text, type: 'success', timeout: alert.timeout });

    // Saving closes the editor. Re-baselining first matters: navigation is guarded by
    // unsavedChangesGuard, which would otherwise see the just-saved edits as unsaved and prompt.
    this.rebaselineAfterSave(result.persisted, !!result.deploymentFailed);

    // The mapping is saved but its connector assignment is not (error alert already raised):
    // stay in the editor so the selection isn't lost and Save can retry the deployment.
    if (result.deploymentFailed) return;

    // The mapping is saved but a subscription write failed (warning already raised). Stay, so the
    // selection survives and Save can retry it; the saved mapping itself is not rolled back.
    if (result.subscriptionFailed) return;
    // Written, or nothing to write: the step starts over from the server state next time.
    this.subscriptionSelection = emptySelection();

    if (activateAfterSave) {
      await this.publishAndActivate();
      // Publishing and activating mutate this.mapping (active, version), which the unsaved-changes
      // check compares as part of the mapping. Without re-baselining, the navigation below finds
      // "unsaved changes" and traps the user in the discard prompt.
      this.rebaselineAfterSave(this.mapping, false);
    }

    // The grid shows its cached list until a reload lands. commitMapping reloaded it before the
    // publish and activation ran, so without this the grid briefly shows the outdated version.
    await this.mappingService.reloadMappings(this.stepperConfiguration.direction);

    this.navigateToGrid();
  }

  /**
   * Second half of Save & Activate. The draft is already saved; a cancelled publish dialog leaves
   * it as a draft, which is what plain Save would have done, so say so rather than closing silently.
   */
  private async publishAndActivate(): Promise<void> {
    const name = this.mapping.name;
    try {
      if (this.mapping.draftDirty) {
        const outcome = await this.withMappingDraft(draft => this.publishService.publishDraft(draft));
        if (outcome.cancelled) {
          this.alertService.add({
            text: this.translateService.instant(gettext('Saved draft for {{name}}. It is not live yet: publish and activate it from the mapping list (Versions).'), { name }),
            type: 'success',
            timeout: ALERT_ACTION_REQUIRED_TIMEOUT
          });
        }
      } else if (!this.mapping.active && this.mapping.version) {
        // Connector-only change: no draft to publish, but an inactive mapping can still be switched on.
        await this.withMappingDraft(draft => this.publishService.activate(draft, draft.version));
      } else {
        this.alertService.info(this.translateService.instant(gettext('{{name}} has no unpublished changes.'), { name }));
      }
    } catch (error) {
      this.alertService.danger(gettext('Saved, but activating the mapping failed'), (error as Error).message);
    }
  }

  /**
   * Asks the server whether it would accept the mapping as it is now, without saving anything.
   * The mapping is assembled exactly as a save does (templates and code encoded), on a copy, so the
   * editor's own state is untouched. Problems open the same drawer a rejected save does.
   */
  async onCheckOnServer(): Promise<void> {
    this.updateTemplatesInEditors();
    const copy = { ...this.mapping } as Mapping;
    const encoded = this.commitService.encodeMappingForCommit(
      copy, this.sourceTemplate, this.targetTemplate, this.mappingCode, this.initialContentSnapshot,
      this.stepperConfiguration.allowTemplateExpansion, this.stepperConfiguration.persistence);
    if ('error' in encoded) {
      this.raiseAlert({ type: 'warning', text: encoded.error });
      return;
    }
    try {
      const result = await this.mappingService.validateMapping(encoded.mapping);
      if (result.valid) {
        this.alertService.success(this.translateService.instant(gettext('The server check found no problems.')));
        return;
      }
      const message = buildBackendErrorMessage(result, '', text => this.translateService.instant(text));
      await this.showValidationIssues(new MappingValidationError(message, result.errors, result.details ?? []));
    } catch (error) {
      this.alertService.danger(this.translateService.instant(gettext('Could not run the server check')), (error as Error).message);
    }
  }

  /**
   * Makes the editor consistent with what the server just stored, so the leave guard sees no
   * unsaved changes and, if the editor is still open, a second Save behaves like a first one.
   *
   * The `lastUpdate` adoption is the load-bearing part: it is the optimistic-concurrency token,
   * the server issues a new one on every draft save, and re-sending the stale one makes the next
   * save fail with "modified concurrently". Re-taking the two snapshots is what stops that second
   * save from writing a draft, or rewriting the deployment, when nothing has changed since.
   */
  private rebaselineAfterSave(persisted: Mapping, deploymentFailed: boolean): void {
    if (persisted) {
      this.patchMapping({
        lastUpdate: persisted.lastUpdate,
        version: persisted.version,
        draftDirty: persisted.draftDirty,
        // Defensive: the editor has no create flow today (it is reached only via /edit/:id), but if
        // one is ever added, a second Save must update rather than create a duplicate.
        ...(persisted.id ? { id: persisted.id } : {})
      });
    }

    this.initialContentSnapshot = captureMappingContentSnapshot(
      this.mapping,
      this.sourceTemplate,
      this.targetTemplate,
      this.mappingCode
    );
    // Keep the old baseline when the deployment write failed, so the selection still counts as
    // changed (unsaved-changes guard) and the next Save retries it.
    if (!deploymentFailed) {
      this.initialDeploymentConnectors = snapshotConnectors(this.deploymentMapEntry);
    }
  }

  onCancel(): void {
    // Navigation itself is guarded by unsavedChangesGuard, so there is no confirmation here —
    // otherwise closing with unsaved edits would prompt twice.
    this.navigateToGrid();
  }

  /**
   * Whether the editor holds edits that have not been saved.
   *
   * Syncs the Monaco editors first: `sourceTemplate`/`targetTemplate` are only written back on
   * {@link updateTemplatesInEditors}, so a comparison without it misses whatever the user typed
   * since the last tab switch — which is exactly the work most worth protecting.
   */
  private hasUnsavedChanges(): boolean {
    if (this.stepperConfiguration.readOnly) return false;

    this.updateTemplatesInEditors();
    const contentChanged = hasMappingContentChanged(
      this.mapping,
      this.sourceTemplate,
      this.targetTemplate,
      this.mappingCode,
      this.initialContentSnapshot
    );
    const connectorsChanged = snapshotConnectors(this.deploymentMapEntry) !== this.initialDeploymentConnectors;
    if (isDevMode() && (contentChanged || connectorsChanged)) {
      // Dev builds only. Says what the prompt is about, so an unexpected "unsaved changes" can be traced to its cause.
      console.info('[mapping editor] unsaved changes:', [
        ...describeMappingContentChanges(
          this.mapping,
          this.sourceTemplate,
          this.targetTemplate,
          this.mappingCode,
          this.initialContentSnapshot
        ),
        ...(connectorsChanged
          ? [`connectors: ${this.initialDeploymentConnectors} -> ${snapshotConnectors(this.deploymentMapEntry)}`]
          : [])
      ]);
    }
    return contentChanged || connectorsChanged || hasPendingSubscriptionChanges(this.subscriptionSelection);
  }

  /** {@link ConfirmsUnsavedChanges} — called by `unsavedChangesGuard` on every way out. */
  async confirmLeaveWithUnsavedChanges(): Promise<boolean> {
    if (!this.hasUnsavedChanges()) return true;

    const modalRef = this.bsModalService.show(ConfirmationModalComponent, {
      initialState: {
        title: gettext('Discard unsaved changes'),
        message: gettext(
          'This mapping has changes that have not been saved. Leaving now discards them.'
        ),
        labels: { ok: gettext('Discard and leave'), cancel: gettext('Keep editing') }
      }
    });
    // defaultValue guards the case where the modal is destroyed without answering:
    // ConfirmationModalComponent.ngOnDestroy completes closeSubject without emitting, and a bare
    // firstValueFrom would then reject with EmptyError and break the navigation outright.
    // Defaulting to false keeps the user in the editor, which is the safe direction.
    return firstValueFrom(modalRef.content!.closeSubject, { defaultValue: false });
  }

  private navigateToGrid(): void {
    // Drop any query string / fragment first, or the end-anchored regex below never matches.
    const gridUrl = this.router.url.split(/[?#]/)[0].replace(/\/edit\/[^\/]+$/, '');
    this.router.navigateByUrl(gridUrl);
  }

  /**
   * Lists the rejected-save problems and, if the user picks one tied to a substitution, switches
   * to the transformation tab and selects it so it is ready to edit.
   */
  private async showValidationIssues(error: MappingValidationError): Promise<void> {
    const drawer = this.bottomDrawerService.openDrawer(MappingValidationDrawerComponent, {
      initialState: {
        issues: error.details,
        errors: error.errors,
        mappingName: this.mapping?.name
      }
    });

    const result = await drawer.instance.result;
    if (result.action !== 'goto') {
      return;
    }

    // Go through the normal transition rather than assigning currentStepIndex: it is queued behind
    // any in-flight tab change and performs the per-tab setup the step depends on.
    await this.onTabSelected(this.TAB_DEFINE_TRANSFORMATION);
    // The tab's content is rendered lazily, so the step only exists once that has been applied.
    await this.whenRendered();
    await this.transformationStepRef()?.onSelectSubstitution(result.index);
    this.cdr.markForCheck();
  }
}
