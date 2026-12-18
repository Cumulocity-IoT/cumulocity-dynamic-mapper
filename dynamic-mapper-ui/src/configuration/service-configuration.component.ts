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
import { HttpStatusCode } from '@angular/common/http';
import { Component, inject, OnDestroy, OnInit, ChangeDetectionStrategy, signal } from '@angular/core';
import { CommonModule } from '@angular/common';
import { AbstractControl, FormBuilder, FormGroup, ReactiveFormsModule, ValidationErrors } from '@angular/forms';
import { ActivatedRoute, Router } from '@angular/router';
import { AlertService, CoreModule } from '@c8y/ngx-components';
import { gettext } from '@c8y/ngx-components/gettext';
import { PopoverModule } from 'ngx-bootstrap/popover';
import { BsModalRef, BsModalService } from 'ngx-bootstrap/modal';
import { saveAs } from 'file-saver';
import { BehaviorSubject, from, map, Subject, takeUntil } from 'rxjs';
import packageJson from '../../package.json';
import { AiAgentService } from '../mapping/core/ai-agent.service';
import { Feature, Operation, SharedService } from '../shared';
import { DEFAULT_SERVICE_LOGS, ServiceConfiguration } from '../shared/configuration/configuration.model';
import { ImportServiceConfigurationComponent } from './import/import-service-configuration.component';

@Component({
  selector: 'd11r-mapping-service-configuration',
  styleUrls: ['./service-configuration.component.style.css'],
  templateUrl: 'service-configuration.component.html',
  changeDetection: ChangeDetectionStrategy.OnPush,
  standalone: true,
  imports: [CoreModule, CommonModule, PopoverModule, ReactiveFormsModule]
})
export class ServiceConfigurationComponent implements OnInit, OnDestroy {

  private alertService = inject(AlertService);
  private sharedService = inject(SharedService);
  private fb = inject(FormBuilder);
  private route = inject(ActivatedRoute);
  private aiAgentService = inject(AiAgentService);
  private readonly router = inject(Router);
  private readonly bsModalService = inject(BsModalService);

  version: string = packageJson.version;
  serviceForm: FormGroup;
  feature: Feature;
  private readonly sectionState = signal<string>('general');
  get section(): string { return this.sectionState(); }
  set section(value: string) { this.sectionState.set(value); }

  serviceConfiguration: ServiceConfiguration = {
    logPayload: true,
    logSubstitution: true,
    logConnectorErrorInBackend: false,
    sendConnectorLifecycle: false,
    sendMappingStatus: true,
    sendSubscriptionEvents: false,
    sendNotificationLifecycle: false,
    outboundMappingEnabled: true,
    deviceIsolationMQTTServiceEnabled: false,
    inboundExternalIdCacheSize: 0,
    inboundExternalIdCacheRetention: 0,
    outboundExternalIdCacheSize: 0,
    outboundExternalIdCacheRetention: 0,
    inventoryCacheSize: 0,
    inventoryCacheRetention: 0,
    flowStateRetention: 1440,
    mappingVersionRetention: 10,
    inventoryFragmentsToCache: ['type'],  // always add type
    maxCPUTimeMS: 5000,  // 5 seconds
    pipelineTimeoutMS: 8000,  // 8 seconds
    maxProcessingAttempts: 5,
    engineRotationThreshold: 1000,
    contextPoolSize: 20,
    jsonataAgent: undefined,
    javaScriptAgent: undefined,
    smartFunctionAgent: undefined,
    suppressDeprecationWarning: false,
    cacheAliasMaps: false,
    externalIdBinding: true,
  };
  agents$: BehaviorSubject<string[]> = new BehaviorSubject([]);
  destroy$: Subject<void> = new Subject<void>();
  private readonly aiAgentDeployedState = signal<boolean>(false);
  get aiAgentDeployed(): boolean { return this.aiAgentDeployedState(); }
  set aiAgentDeployed(value: boolean) { this.aiAgentDeployedState.set(value); }
  private readonly aiCapabilitiesDisabledState = signal<boolean>(false);
  get aiCapabilitiesDisabled(): boolean { return this.aiCapabilitiesDisabledState(); }
  set aiCapabilitiesDisabled(value: boolean) { this.aiCapabilitiesDisabledState.set(value); }
  private readonly inventoryFragmentsListState = signal<string[]>(['']);
  get inventoryFragmentsList(): string[] { return this.inventoryFragmentsListState(); }
  set inventoryFragmentsList(value: string[]) { this.inventoryFragmentsListState.set(value); }

  trackByFragmentFn(index: number, _item: unknown) {
    return index;
  }

  /** Text for the aria-live region; screen readers announce each add and remove. */
  readonly fragmentLiveMessage = signal('');

  private announceFragment(message: string) {
    this.fragmentLiveMessage.set(message);
    setTimeout(() => this.fragmentLiveMessage.set(''), 1000);
  }

  addFragment() {
    this.inventoryFragmentsList.push('');
    this.announceFragment('Item added');
  }

  removeFragment(index: number) {
    this.inventoryFragmentsList.splice(index, 1);
    // Keep one empty row so the list never has zero rows and always offers an add button.
    if (this.inventoryFragmentsList.length === 0) {
      this.inventoryFragmentsList.push('');
    }
    this.announceFragment('Item removed');
  }


  async ngOnInit() {
    this.feature = this.route.snapshot.data['feature'];
    this.initializeForm();
    await this.loadData();
    this.initializeSettingsSection();
    this.restoreExpertMode();
    this.subscribeToAIAgents();
  }

  ngOnDestroy(): void {
    this.destroy$.next();
    this.destroy$.complete();
  }

  private initializeSettingsSection(): void {
    const href = this.router.url;
    if (href.includes('/serviceConfiguration/processing')) {
      this.section = 'processing';
    } else if (href.includes('/serviceConfiguration/ai')) {
      this.section = 'ai';
    } else if (href.includes('/serviceConfiguration/caching')) {
      this.section = 'caching';
    } else if (href.includes('/serviceConfiguration/monitoring')
      // 'logging' is the pre-6.5 path; keep it working so bookmarks do not 404 into General.
      || href.includes('/serviceConfiguration/logging')) {
      this.section = 'monitoring';
    } else {
      this.section = 'general';
    }
  }

  /**
   * Settings that require understanding the runtime internals (GraalVM engine sizing, alias-map
   * caching, per-substitution logging). Hidden by default so the tabs show what an administrator
   * actually has to decide; revealed by the "Expert settings" toggle.
   *
   * Keyed by section so the "N settings hidden" hint below the list can be accurate — a count of
   * *everything* hidden would be misleading on a tab that hides nothing.
   */
  private static readonly EXPERT_SETTINGS: Readonly<Record<string, string[]>> = {
    general: ['outboundMappingEnabled', 'deviceIsolationMQTTServiceEnabled'],
    processing: ['supportESM', 'engineRotationThreshold', 'contextPoolSize'],
    caching: ['cacheAliasMaps', 'flowStateRetention'],
    monitoring: [
      'logSubstitution',
      'logConnectorErrorInBackend',
      'serviceLogs.enabled',
      'serviceLogs.minLevel',
      'serviceLogs.retentionHours',
      'serviceLogs.intervalMs',
      'serviceLogs.maxLinesPerRun',
      'serviceLogs.maxEventBytes',
      'serviceLogs.maxMessageBytes',
      'serviceLogs.bufferLines',
      'serviceLogs.retentionEnabled',
      'serviceLogs.retentionIntervalMs'
    ]
  };

  private static readonly EXPERT_MODE_STORAGE_KEY = 'dynamic-mapper.serviceConfiguration.expertMode';

  private readonly expertModeState = signal<boolean>(false);
  get expertMode(): boolean { return this.expertModeState(); }
  set expertMode(value: boolean) { this.expertModeState.set(value); }

  /** How many settings the current tab is hiding, for the hint under the list. */
  get hiddenExpertCount(): number {
    return ServiceConfigurationComponent.EXPERT_SETTINGS[this.section]?.length ?? 0;
  }

  toggleExpertMode(): void {
    this.expertMode = !this.expertMode;
    try {
      localStorage.setItem(
        ServiceConfigurationComponent.EXPERT_MODE_STORAGE_KEY,
        String(this.expertMode)
      );
    } catch {
      // Private browsing / blocked storage: the preference simply does not persist.
    }
  }

  private restoreExpertMode(): void {
    try {
      this.expertMode =
        localStorage.getItem(ServiceConfigurationComponent.EXPERT_MODE_STORAGE_KEY) === 'true';
    } catch {
      this.expertMode = false;
    }
  }

  /**
   * The JavaScript CPU budget is nested inside the end-to-end pipeline budget: if the pipeline
   * timeout is not strictly larger, the callback cancels the pipeline before the JavaScript can
   * ever reach its own limit, making `maxCPUTimeMS` unreachable. The backend defends itself by
   * raising the value at runtime; catching it here means the user sees what they actually get.
   */
  static pipelineTimeoutExceedsCpuBudget(group: AbstractControl): ValidationErrors | null {
    const cpu = Number(group.get('maxCPUTimeMS')?.value);
    const pipeline = Number(group.get('pipelineTimeoutMS')?.value);
    if (!Number.isFinite(cpu) || !Number.isFinite(pipeline) || cpu <= 0) {
      return null;
    }
    return pipeline > cpu ? null : { pipelineTimeoutTooSmall: { cpu, pipeline } };
  }

  private initializeForm(): void {
    this.serviceForm = this.fb.group({
      logPayload: [''],
      logSubstitution: [''],
      logConnectorErrorInBackend: [''],
      sendConnectorLifecycle: [''],
      sendMappingStatus: [''],
      sendSubscriptionEvents: [''],
      sendNotificationLifecycle: [''],
      outboundMappingEnabled: [''],
      deviceIsolationMQTTServiceEnabled: [''],
      inboundExternalIdCacheSize: [''],
      inboundExternalIdCacheRetention: [''],
      outboundExternalIdCacheSize: [''],
      outboundExternalIdCacheRetention: [''],
      inventoryCacheRetention: [''],
      inventoryCacheSize: [''],
      flowStateRetention: [''],
      mappingVersionRetention: [''],
      maxCPUTimeMS: [''],
      pipelineTimeoutMS: [''],
      maxProcessingAttempts: [''],
      engineRotationThreshold: [''],
      contextPoolSize: [''],
      supportESM: [''],
      jsonataAgent: [''],
      javaScriptAgent: [''],
      smartFunctionAgent: [''],
      suppressDeprecationWarning: [''],
      cacheAliasMaps: [''],
      externalIdBinding: [''],
      serviceLogs: this.fb.group({
        enabled: [DEFAULT_SERVICE_LOGS.enabled],
        minLevel: [DEFAULT_SERVICE_LOGS.minLevel],
        intervalMs: [DEFAULT_SERVICE_LOGS.intervalMs],
        maxLinesPerRun: [DEFAULT_SERVICE_LOGS.maxLinesPerRun],
        maxChunkBytes: [DEFAULT_SERVICE_LOGS.maxChunkBytes],
        maxRecordBytes: [DEFAULT_SERVICE_LOGS.maxRecordBytes],
        maxBufferedRecords: [DEFAULT_SERVICE_LOGS.maxBufferedRecords],
        retentionHours: [DEFAULT_SERVICE_LOGS.retentionHours],
        retentionEnabled: [DEFAULT_SERVICE_LOGS.retentionEnabled],
        retentionIntervalMs: [DEFAULT_SERVICE_LOGS.retentionIntervalMs]
      }),
    }, { validators: ServiceConfigurationComponent.pipelineTimeoutExceedsCpuBudget });
  }

  /** Listed agents, plus the saved name when it is not (or no longer) listed, so the select never blanks it. */
  agentOptions(control: 'jsonataAgent' | 'smartFunctionAgent'): string[] {
    const listed = this.agents$.value;
    const current = this.serviceForm?.get(control)?.value;
    return current && !listed.includes(current) ? [current, ...listed] : listed;
  }

  private subscribeToAIAgents(): void {
    from(this.aiAgentService.getAISettings().then(async settings => {
      this.aiCapabilitiesDisabled = settings.killSwitch;
      return settings.killSwitch ? [] : this.aiAgentService.getAIAgents();
    }))
      .pipe(
        map(agents => agents.map(agent => agent.name)),
        takeUntil(this.destroy$)
      )
      .subscribe({
        next: agentNames => {
          this.agents$.next(agentNames);
          this.aiAgentDeployed = agentNames.length > 0;
        },
        error: error => {
          console.error('Failed to check AI agent availability:', error);
          this.aiCapabilitiesDisabled = false;
          this.agents$.next([]);
          this.aiAgentDeployed = false;
        }
      });
  }

  private readonly SPARKPLUGB_BIRTH_FRAGMENTS = ['sparkPlugB_NBIRTH', 'sparkPlugB_DBIRTH'];

  async loadData(): Promise<void> {
    this.serviceConfiguration = await this.sharedService.getServiceConfiguration();
    const visibleFragments = (this.serviceConfiguration.inventoryFragmentsToCache ?? [])
      .filter(f => !this.SPARKPLUGB_BIRTH_FRAGMENTS.includes(f.trim()));

    this.inventoryFragmentsList = visibleFragments.length > 0 ? [...visibleFragments] : [''];

    this.serviceForm.patchValue({
      ...this.serviceConfiguration,
    });
    this.savedSnapshot = this.currentSnapshot();
  }

  /** Form values plus the cached-fragments list (which lives outside the form) as last loaded/saved. */
  private readonly savedSnapshotState = signal<string>('');
  private get savedSnapshot(): string { return this.savedSnapshotState(); }
  private set savedSnapshot(value: string) { this.savedSnapshotState.set(value); }

  private currentSnapshot(): string {
    return JSON.stringify([
      this.serviceForm.getRawValue(),
      this.inventoryFragmentsList.map(f => f.trim()).filter(f => f.length > 0)
    ]);
  }

  /**
   * Save is only enabled when something differs from the loaded/saved configuration. Until the
   * configuration has loaded there is no snapshot to compare with, and the empty form would
   * otherwise count as changed and enable Save.
   */
  get isDirty(): boolean {
    return !!this.savedSnapshot && this.currentSnapshot() !== this.savedSnapshot;
  }

  async clickedClearInboundExternalIdCache() {
    await this.clearCache('INBOUND_ID_CACHE');
  }

  async clickedClearOutboundExternalIdCache() {
    await this.clearCache('OUTBOUND_ID_CACHE');
  }

  async clickedClearInventoryCache() {
    await this.clearCache('INVENTORY_CACHE');
  }

  async clickedClearFlowStateCache() {
    await this.clearCache('FLOW_STATE_CACHE');
  }

  async clickedRotateGraalVMEngine() {
    const response = await this.sharedService.runOperation({
      operation: Operation.ROTATE_GRAALVM_ENGINE,
    });
    if (response.status === HttpStatusCode.Created) {
      this.alertService.success(gettext('GraalVM Engine rotation triggered.'));
    } else {
      this.alertService.danger(gettext('Failed to rotate GraalVM Engine!'));
    }
  }

  private async clearCache(cacheId: string): Promise<void> {
    const response = await this.sharedService.runOperation({
      operation: Operation.CLEAR_CACHE,
      parameter: { cacheId }
    });

    if (response.status === HttpStatusCode.Created) {
      this.alertService.success(gettext('Cache cleared.'));
    } else {
      this.alertService.danger(gettext('Failed to clear cache!'));
    }
  }

  /**
   * Writes the tenant's current service configuration to a JSON file.
   *
   * <p>A snapshot for restoring after a reset, so it deliberately contains the whole document —
   * including `codeTemplates`, which `ServiceConfigurationService.initialize()` wipes along with
   * everything else and which may hold Smart Function templates written by the customer.
   * There are no credentials in this document, unlike a connector export.
   */
  async clickedExportServiceConfiguration(): Promise<void> {
    try {
      // Read through the service rather than the form: the form only binds the settings the UI
      // renders, and a snapshot has to cover the whole document.
      const configuration = await this.sharedService.getServiceConfiguration();
      const blob = new Blob([JSON.stringify(configuration, undefined, 2)], {
        type: 'application/json'
      });
      saveAs(blob, 'service-configuration.json');
    } catch (error) {
      this.alertService.danger(gettext('Failed to export the service configuration'));
    }
  }

  clickedImportServiceConfiguration(): void {
    const modalRef: BsModalRef = this.bsModalService.show(ImportServiceConfigurationComponent, {
      initialState: {}
    });
    modalRef.content.closeSubject
      .pipe(takeUntil(this.destroy$))
      .subscribe(async (didImport: boolean) => {
        if (didImport) {
          // The restored document is what the service now holds — reload so the form shows it
          // instead of the values the user was looking at before the import.
          await this.loadData();
        }
        modalRef.hide();
      });
  }

  get pipelineTimeoutInvalid(): boolean {
    return !!this.serviceForm?.errors?.['pipelineTimeoutTooSmall'];
  }

  async clickedSaveServiceConfiguration() {
    if (this.pipelineTimeoutInvalid) {
      this.alertService.danger(
        gettext('The processing timeout must be greater than the CPU time limit.')
      );
      return;
    }
    // getRawValue() instead of value: disabled controls are omitted from `value`, which used to
    // silently wipe the AI agent names on every save while those controls were disabled.
    const conf = this.serviceForm.getRawValue();

    conf.inventoryFragmentsToCache = this.inventoryFragmentsList
      .map(f => f.trim())
      .filter(f => f.length > 0 && !this.SPARKPLUGB_BIRTH_FRAGMENTS.includes(f));

    conf.javaScriptAgent = this.trimOrUndefined(conf['javaScriptAgent']);
    conf.jsonataAgent = this.trimOrUndefined(conf['jsonataAgent']);
    conf.smartFunctionAgent = this.trimOrUndefined(conf['smartFunctionAgent']);

    const response = await this.sharedService.updateServiceConfiguration(conf);

    if (response.status >= 200 && response.status < 300) {
      this.alertService.success(gettext('Update successful'));
      this.savedSnapshot = this.currentSnapshot();
    } else {
      this.alertService.danger(gettext('Failed to update service configuration'));
    }
  }

  private trimOrUndefined(value: string | null | undefined): string | undefined {
    return value?.trim() || undefined;
  }
}
