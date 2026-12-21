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
  ChangeDetectionStrategy,
  ChangeDetectorRef,
  Component,
  EventEmitter,
  inject,
  OnDestroy,
  OnInit,
  Output,
  ViewChild,
  ViewEncapsulation, viewChild, input } from '@angular/core';
import { AlertService, CoreModule } from '@c8y/ngx-components';
import { gettext } from '@c8y/ngx-components/gettext';
import { TranslateService } from '@ngx-translate/core';
import { BsModalService } from 'ngx-bootstrap/modal';
import { BehaviorSubject, firstValueFrom, ReplaySubject, Subject, takeUntil } from 'rxjs';
import { Content } from 'vanilla-jsoneditor';
import {
  ConfirmationModalComponent,
  ContentChanges,
  Direction,
  isJsonObject,
  JsonEditorComponent,
  JsonObject,
  Mapping,
  MappingType,
  StepperConfiguration,
  Template,
  isSmartFunction
} from '../../shared/';
import { DynamicMapperRequest, TestResult, TestContext, MappingTokens } from '../../shared/mapping/processor/processor.model';
import { TestingService } from '../core/testing.service';
import { patchC8YTemplateForTesting, sortObjectKeys } from '../../shared/mapping/util';
import { CollapseModule } from 'ngx-bootstrap/collapse';
import { PopoverModule } from 'ngx-bootstrap/popover';
import { CommonModule } from '@angular/common';

interface TestingModel {
  results: DynamicMapperRequest[];
  request?: Template;
  response?: Template;
  logs?: string[];
}

/** JSON.stringify with object keys sorted, so two payloads that differ only in key order compare equal. */
function stableStringify(value: unknown): string {
  return JSON.stringify(value, (_key, v) =>
    v && typeof v === 'object' && !Array.isArray(v)
      ? Object.fromEntries(Object.entries(v as Record<string, unknown>).sort(([a], [b]) => a.localeCompare(b)))
      : v
  );
}

@Component({
  selector: 'd11r-mapping-testing',
  templateUrl: 'mapping-step-testing.component.html',
  styleUrls: ['../../shared/mapping/mapping.style.css'],
  encapsulation: ViewEncapsulation.None,
  standalone: true,
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [CoreModule, CommonModule, PopoverModule, CollapseModule, JsonEditorComponent]


})
export class MappingStepTestingComponent implements OnInit, OnDestroy {
  readonly mapping = input<Mapping>();
  /** The Connector tab has changes that are not saved yet; an outbound Live Test ignores them. */
  readonly connectorsUnsaved = input(false);
  readonly stepperConfiguration = input<StepperConfiguration>();
  readonly updateTestingTemplate = input<ReplaySubject<Mapping>>();
  @Output() sourceTemplateChanged = new EventEmitter<Template>();

  readonly editorTestingPayload = viewChild<JsonEditorComponent>('editorTestingPayload');
  readonly editorTestingRequest = viewChild<JsonEditorComponent>('editorTestingRequest');
  readonly editorTestingResponse = viewChild<JsonEditorComponent>('editorTestingResponse');

  // Template helpers
  readonly Direction = Direction;
  readonly MappingType = MappingType;
  readonly isSmartFunction = isSmartFunction;

  // Editor configurations
  readonly editorOptionsDefault = {
    mode: 'tree',
  removeModes: ['table'],
    mainMenuBar: true,
    navigationBar: false,
    statusBar: false,
    readOnly: true
  } as const;

  readonly editorOptionsSource = {
    mode: 'tree',
    mainMenuBar: true,
    removeModes: ['table'],
    navigationBar: false,
    statusBar: false,
    readOnly: false
  } as const;

  // Services
  private readonly testingService = inject(TestingService);
  private readonly alertService = inject(AlertService);
  private readonly bsModalService = inject(BsModalService);
  private readonly translateService = inject(TranslateService);
  private readonly cdr = inject(ChangeDetectorRef);
  private readonly destroy$ = new Subject<void>();

  /**
   * Translates a message and fills its {{placeholders}}. Every key is wrapped in gettext() at the call site, so
   * the extractor finds it; the key is the English text (the app's missing-translation handler interpolates it).
   */
  private t(key: string, params?: Record<string, unknown>): string {
    return this.translateService.instant(key, params);
  }

  // State
  testingModel: TestingModel = { results: [] };
  testMapping!: Mapping;
  sourceTemplate: Template | undefined;
  sourceSystem = '';
  targetSystem = '';
  selectedResult$ = new BehaviorSubject<number>(-1);
  isLoading = false; // Tracks whether a test request is in progress
  /** Which button started the running test, so only that one shows the spinner. */
  runningTest: 'dryRun' | 'liveTest' | undefined;
  /** Whether the results on screen come from a Live Test; their empty response is then not a test-mode effect. */
  private lastRunWasLive = false;
  /** INFO lines that report the outcome of one run. They belong to that run: the next run drops them. */
  private runOutcomeLines = new Set<string>();
  showResponse = false; // Controls collapsible response section
  showConsole = true; // Controls collapsible console section (expanded by default)
  currentApi: string | undefined;
  currentPublishTopic: string | undefined;
  /** Context-level, so it comes from TestResult itself rather than the selected request. */
  generatedKey: string | undefined;

  async ngOnInit(): Promise<void> {
    this.initializeMapping();
    try {
      await this.testingService.resetMockCache();
    } catch (error) {
      this.handleError(gettext('Failed to clear cache'), error);
    }
    this.setupSubscriptions();
  }

  ngOnDestroy(): void {
    this.destroy$.next();
    this.destroy$.complete();
    this.selectedResult$.complete();
  }

  // ===== PUBLIC API =====

  async onTestTransformation(): Promise<void> {
    await this.executeTest(false);
  }

  async onSendTest(): Promise<void> {
    await this.executeTest(true);
  }

  async onResetTransformation(): Promise<void> {
    try {
      // Patch a copy rather than mutating this.sourceTemplate in place: the payload editor's
      // [data] input is only re-applied on reference change, and testMapping/mapping.sourceTemplate
      // (the strings actually sent to the backend) must be resynced with the freshly patched id too.
      const patchedTemplate = { ...(this.sourceTemplate as JsonObject | undefined) };
      patchC8YTemplateForTesting(patchedTemplate, this.testMapping);
      this.syncPayload(patchedTemplate, undefined, false);
      this.resetTestingModel();
      this.updateEditors();

      await this.testingService.resetMockCache();
    } catch (error) {
      this.handleError(gettext('Failed to reset transformation'), error);
    }
  }

  onNextTestResult(): void {
    const nextIndex = this.getNextVisibleResultIndex();
    this.displayTestResult(nextIndex);
  }

  onSourceTemplateChanged(content: ContentChanges): void {
    const contentAsJson = this.parseJsonContent(content.updatedContent);
    // The editor can report a change that only re-serializes the same payload (key order,
    // whitespace, or on load). Treating that as an edit would mark the mapping as changed.
    const unchanged = stableStringify(contentAsJson) === stableStringify(this.sourceTemplate);
    this.syncPayload(contentAsJson, this.extractTopicSample(contentAsJson), !unchanged);
    // A shown result belongs to the previous payload. Keeping it would present stale output as the
    // result of the edited payload, and Dry Run stays disabled while a result is shown.
    if (!unchanged && this.testingModel.results.length > 0) {
      this.resetTestingModel();
      this.updateEditors();
    }
  }

  /**
   * True when neither testing action is permitted for this mapping — currently the
   * ANY_PAYLOAD + SMART_FUNCTION combination, which turns off both flags. Every button in the
   * action bar is then permanently dead (no user action can enable them), so the bar is replaced
   * by an explanation rather than showing inert controls.
   */
  get testingUnavailable(): boolean {
    return !this.stepperConfiguration()?.allowTestTransformation
      && !this.stepperConfiguration()?.allowTestSending;
  }

  get liveTestTitle(): string {
    return this.mapping()?.direction === Direction.OUTBOUND
      ? gettext('Publishes the result to the connected broker')
      : gettext('Sends the result to Cumulocity using a test device');
  }

  get testHelpText(): string {
    const dryRun = this.t(gettext('Dry Run runs the mapping without writing anything to your tenant.'));
    if (this.mapping()?.direction === Direction.OUTBOUND) {
      return this.t(gettext('Dry Run runs the mapping without sending anything.'))
        + ' ' + this.t(gettext('Live Test publishes the result to the connected broker and needs a mapping that uses an external id.'));
    }
    return dryRun + ' '
      + this.t(gettext('Live Test sends the result to Cumulocity using a test device registered as "d11r_liveTest_" + the external id, so the real device is never touched, and needs a mapping that uses an external id.'))
      + ' ' + this.t(gettext('Test devices are listed under Monitoring > Test device.'));
  }

  disableTestSending(): boolean {
    return this.liveTestDisabledReason !== undefined;
  }

  /**
   * Why Live Test cannot be clicked right now, or undefined when it can. Shown as the button's tooltip:
   * a disabled button with no explanation leaves the user guessing. A Dry Run is not required first: its
   * lookups are mocked, so a mapping that enriches from the inventory produces no request there and could
   * otherwise never be Live Tested.
   */
  get liveTestDisabledReason(): string | undefined {
    if (!this.stepperConfiguration().allowTestSending) {
      return gettext('Live Test is not available for this combination of payload type and transformation type');
    }
    if (!this.testMapping.useExternalId) {
      return gettext('Live Test needs a mapping that uses an external ID');
    }
    return undefined;
  }

  /** Dry Run is disabled while a result is shown; say how to get it back. */
  get dryRunTitle(): string {
    return this.testingModel.results.length > 0
      ? gettext('Use Reset Dry Run to run it again')
      : gettext('Runs the mapping without writing anything to your tenant');
  }

  // ===== PRIVATE METHODS =====

  /**
   * The test sends the `payload` string of the source template rather than the template itself.
   * Only inbound: an outbound Any Payload mapping reads a Cumulocity JSON object, and only its output is free-form.
   */
  protected requiresRawPayload(): boolean {
    return this.testMapping?.mappingType === MappingType.HEX ||
           this.testMapping?.mappingType === MappingType.FLAT_FILE ||
           (this.testMapping?.mappingType === MappingType.ANY_PAYLOAD &&
            this.testMapping?.direction !== Direction.OUTBOUND);
  }

  /** Whitespace and line terminators only matter for text formats; ANY_PAYLOAD carries base64. */
  private isLineTerminatorSensitive(): boolean {
    return this.requiresRawPayload() && this.testMapping?.mappingType !== MappingType.ANY_PAYLOAD;
  }

  private initializeMapping(): void {
    // A mapping without a direction is treated as inbound; the host's mapping is not modified.
    const isInbound = (this.mapping().direction ?? Direction.INBOUND) === Direction.INBOUND;
    this.sourceSystem = isInbound ? 'Broker' : 'Cumulocity';
    this.targetSystem = isInbound ? 'Cumulocity' : 'Broker';

    // Initialize testMapping with the full mapping object
    this.updateTestMapping(this.mapping());

    // Initialize testing model with the payload
    this.resetTestingModel();
  }

  private setupSubscriptions(): void {
    this.updateTestingTemplate()
      .pipe(takeUntil(this.destroy$))
      .subscribe(mapping => {
        this.updateTestMapping(mapping);
        this.resetTestingModel();
        // OnPush: the host pushes a new test mapping when its templates or code change, outside any event here.
        this.cdr.markForCheck();
      });
  }

  private updateTestMapping(testMapping: Mapping): void {
    try {
      this.testMapping = testMapping;
      this.sourceTemplate = JSON.parse(testMapping.sourceTemplate);

      if (testMapping.direction === Direction.OUTBOUND) {
        sortObjectKeys(this.sourceTemplate);
      }
    } catch (error) {
      this.handleError(gettext('Failed to update test mapping'), error);
    }
  }

  private resetTestingModel(): void {
    const logs: string[] = this.isLineTerminatorSensitive()
      ? ['INFO ' + this.t(gettext('Validate the mapping logic with real payloads. The specific parsing of whitespace and line terminators (CR/LF) may differ from the test environment, potentially altering the results.'))]
      : [];
    this.testingModel = { results: [], request: {}, response: {}, logs };
    this.selectedResult$.next(-1);
    this.currentApi = undefined;
    this.currentPublishTopic = undefined;
    this.generatedKey = undefined;
  }

  private updateEditors(): void {
    // Data is already sorted in displayTestResult(), pass it directly
    this.editorTestingRequest()?.set(this.testingModel.request);
    // Handle null response for test mode (don't try to sort null)
    this.editorTestingResponse()?.set(this.testingModel.response);
  }

  private getNextVisibleResultIndex(): number {
    const { results } = this.testingModel;
    const current = this.selectedResult$.getValue();
    let nextIndex = current;

    do {
      nextIndex = (nextIndex >= results.length - 1) ? 0 : nextIndex + 1;
    } while (nextIndex !== current && results[nextIndex]?.hidden);

    return nextIndex;
  }

  private displayTestResult(index: number): void {
    this.selectedResult$.next(index);

    const result = this.testingModel.results[index];

    if (result) {
      this.testingModel.request = sortObjectKeys(result.request);
      this.currentApi = result.api;
      this.currentPublishTopic = result.publishTopic;

      if (result.response) {
        this.testingModel.response = sortObjectKeys(result.response);
      } else {
        this.testingModel.response = {};
        const testModeMsg = 'INFO ' + this.t(gettext('No response in test mode. Data operations (MEASUREMENT, EVENT, ALARM) are prepared but not executed. Use "Live Test" to get actual responses.'));
        // The hint belongs to a Dry Run only. A Live Test (for example an outbound publish) has no response
        // either, and the hint carried over from an earlier Dry Run would tell the user to press the button
        // they just pressed.
        const others = (this.testingModel.logs ?? []).filter(l => l !== testModeMsg);
        this.testingModel.logs = this.lastRunWasLive ? others : [testModeMsg, ...others];
      }
    } else {
      this.testingModel.request = {};
      this.testingModel.response = {};
    }

    this.updateEditors();
  }

  private async executeTest(sendPayload: boolean, assumeDeviceExists = false): Promise<void> {
    this.isLoading = true;
    this.runningTest = sendPayload ? 'liveTest' : 'dryRun';
    try {
      const result = await this.performTest(sendPayload, assumeDeviceExists);
      await this.handleTestResult(result, sendPayload, assumeDeviceExists);
      this.lastRunWasLive = sendPayload;
      if (this.testingModel.results.length > 0) {
        this.displayTestResult(0);
      }
      // Results are reported in the console, so a collapsed console is opened when a run wrote to it.
      // After displayTestResult: it adds the "No response in test mode" line of a Dry Run.
      if (this.testingModel.logs?.length) {
        this.showConsole = true;
      }
    } catch (error) {
      this.handleError(gettext('Test execution failed'), error);
    } finally {
      this.isLoading = false;
      this.runningTest = undefined;
      // OnPush: the results, console, and loading flags all change after awaits, outside any event.
      this.cdr.markForCheck();
    }
  }


  /**
   * The editors show JSON objects. A request or response that is something else (the CSV or hex text an
   * outbound mapping publishes, the error text of a failed call) used to make JSON.parse throw, which
   * discarded the whole result and its errors; sorting the keys of such text would also have turned it
   * into one entry per character. It is shown as { "payload": <text> } instead, and the caller adds a note.
   */
  private toEditable(value: unknown): { value: Template | undefined; wrapped: boolean } {
    // The request and response come from the backend as untyped JSON, so the casts below are at that boundary.
    if (typeof value !== 'string' || value === '') {
      return { value: value as Template | undefined, wrapped: false };
    }
    const parsed = this.tryParse(value);
    if (isJsonObject(parsed)) {
      return { value: parsed, wrapped: false };
    }
    return { value: { payload: (parsed === undefined ? value : parsed) as Template }, wrapped: true };
  }

  private parseRequestResponse(req: DynamicMapperRequest): { request: DynamicMapperRequest; wrapped: boolean } {
    const request = this.toEditable(req.request);
    const response = this.toEditable(req.response);
    return {
      request: { ...req, request: request.value, response: response.value },
      wrapped: request.wrapped || response.wrapped
    };
  }

  // Keeps the testing component's own payload state (editor payload and the mapping copy that is
  // sent to the backend) in step.
  // propagate = true additionally tells the host (which writes it into the mapping being edited), so that a payload the user deliberately edited here becomes the mapping's source
  // template. Running a test or resetting must NOT propagate: it would rewrite the live mapping
  // (and store the test-only patched device id in it), and the editor would then report unsaved
  // changes although the user changed nothing.
  // topicSample is only provided when called from the editor onChange handler.
  private syncPayload(parsedContent: Template | undefined | null, topicSample?: string, propagate = false): void {
    const sourceTemplateStr = JSON.stringify(parsedContent || {});
    this.sourceTemplate = parsedContent;
    this.testMapping = {
      ...this.testMapping,
      sourceTemplate: sourceTemplateStr,
      ...(topicSample ? { mappingTopicSample: topicSample } : {})
    };
    if (propagate) {
      this.sourceTemplateChanged.emit(parsedContent);
    }
  }

  private async performTest(sendPayload: boolean, assumeDeviceExists = false): Promise<TestResult> {
    // Always read directly from the editor to capture the latest content,
    // regardless of whether onChange fired (tree-mode edits may not always trigger it)
    this.syncPayload(this.editorTestingPayload()?.get() ?? this.sourceTemplate, undefined, false);

    // Raw-payload types carry their text in a `payload` property. An ANY_PAYLOAD mapping handled by a
    // Java extension can instead have a plain JSON source template (the shipped IN-17 sample): then
    // there is no `payload` property, the request went out without one and the backend answered 400.
    const rawPayload = this.sourceTemplate?.['payload'];
    const extractedPayload = this.requiresRawPayload()
      ? (typeof rawPayload === 'string' || this.testMapping.mappingType !== MappingType.ANY_PAYLOAD
          ? rawPayload
          : this.testMapping.sourceTemplate)
      : this.testMapping.sourceTemplate;

    // Create test context and call remote testing endpoint
    const testContext: TestContext = {
      // "Assume the device exists" applies to this one run only. It used to be written into testMapping,
      // so every later Dry Run (and a Live Test) silently carried it and the dialog never came back.
      mapping: assumeDeviceExists ? { ...this.testMapping, createNonExistingDevice: true } : this.testMapping,
      payload: extractedPayload,
      send: sendPayload
    };

    const result = await this.testingService.testMapping(testContext);

    // Convert request and response from JSON string to object for all items
    const parsed = result.requests.map(req => this.parseRequestResponse(req));
    this.testingModel.results = parsed.map(p => p.request);
    this.generatedKey = result.key;
    // INFO lines of the previous run are kept, except its outcome: this run reports its own, and keeping the old
    // one listed a Live Test's result twice (once above the console output, once below).
    const staticLogs = this.testingModel.logs?.filter(l => l.startsWith('INFO') && !this.runOutcomeLines.has(l)) ?? [];
    this.runOutcomeLines.clear();
    if (parsed.some(p => p.wrapped)) {
      staticLogs.push('INFO ' + this.t(gettext('A request or response is not a JSON object, so it is shown as text under "payload".')));
    }
    if (result.requests.some(req => req.binaryPayload)) {
      staticLogs.push('INFO ' + this.t(gettext('A binary payload is sent as bytes. The text shown is the Base64 or hexadecimal text it was decoded from.')));
    }
    const warningLogs = (result.warnings ?? []).map(w => `WARNING: ${w}`);
    // INFO lines of the previous run are kept above; the notes pushed for this run repeat them on the next
    // run (Dry Run, then Live Test), so each line is listed once.
    this.testingModel.logs = [...new Set(staticLogs), ...(result.logs ?? []), ...warningLogs];

    return result;
  }

  private async handleTestResult(result: TestResult, sendPayload: boolean, assumeDeviceExists = false): Promise<void> {
    // A device that does not exist is reported either as a warning (flow / extension mappings
    // produce no request) or as an error (substitution mappings fail resolving the source id).
    // Both carry the same marker. For a Dry Run, offer to re-run assuming the device exists.
    // A Live Test never offers this: it runs against a test device, and creating a real device
    // through createNonExistingDevice would leave an untagged device behind.
    const deviceNotFound = [...(result.warnings ?? []), ...(result.errors ?? [])].some(m =>
      m.includes('createNonExistingDevice is disabled')
    );
    // Already enabled: the failure has another cause and re-running with the flag set cannot fix it.
    if (deviceNotFound && !sendPayload && !assumeDeviceExists && !this.testMapping.createNonExistingDevice) {
      const confirmed = await this.showConfirmation(
        gettext('Device does not exist'),
        gettext('The referenced device does not exist and createNonExistingDevice is disabled for this mapping. Do you want to assume for this test that the device exists?'),
        { ok: gettext('Assume device exists'), cancel: gettext('Cancel') }
      );
      if (confirmed) {
        await this.executeTest(sendPayload, true);
        return;
      }
    }

    if (!result.success) {
      const errorLogs = (result.errors ?? []).map(e => `ERROR: ${e}`);
      this.testingModel.logs = [...(this.testingModel.logs ?? []), ...errorLogs];
      if (sendPayload && this.mapping()?.direction === Direction.OUTBOUND && this.connectorsUnsaved()) {
        this.addOutcomeLine('INFO ' + this.t(gettext('Live Test uses the saved connector selection; your unsaved changes in the Connector tab are not applied. Save to apply them.')));
      }
      // The errors are listed in the console output; no alert repeats them.
      return;
    }

    if (result.requests.length === 0) {
      // Success without a request (filter, a Smart Function returning nothing, ...). Without a line
      // here the console reads "No console output" and a Live Test would claim it created something.
      const note = 'INFO ' + this.t(sendPayload
        ? gettext('The mapping produced no request, so nothing was sent.')
        : gettext('The mapping produced no request for this payload.'));
      this.addOutcomeLine(note);
      return;
    }

    if (sendPayload) {
      // The console is the record of a run; no alert repeats the result. Warnings are already in the console.
      this.addOutcomeLine('INFO ' + this.describeSendResult(result));
    }
  }

  /** Appends a line that reports the outcome of the current run to the console. */
  private addOutcomeLine(line: string): void {
    this.runOutcomeLines.add(line);
    this.testingModel.logs = [...(this.testingModel.logs ?? []), line];
  }

  /**
   * Says what a successful send created and for which device, e.g.
   * "Live test successful: created alarm 1684457 on device 491713288 (c8y_Serial 862524060507262)."
   * The bare id alone does not tell the user whether it is an alarm, an event or the device itself.
   */
  describeSendResult(result: TestResult): string {
    if (this.mapping()?.direction === Direction.OUTBOUND) {
      return this.describePublishResult(result);
    }
    const first = result.requests?.[0];
    const rawResponse = first?.response;
    const response = typeof rawResponse === 'string' ? this.tryParse(rawResponse) : rawResponse;
    const id = (response as { id?: string } | null | undefined)?.id;
    const api = (first?.api ?? '').toUpperCase();
    const externalId = first?.externalId
      ? ` (${first.externalIdType ? first.externalIdType + ' ' : ''}${first.externalId})`
      : '';

    let text: string;
    if (api === 'INVENTORY') {
      // The created or updated object is the device itself.
      const deviceId = id ?? first?.sourceId;
      text = deviceId
        ? this.t(gettext('Live test successful: device {{deviceId}}{{externalId}} created or updated.'), { deviceId, externalId })
        : this.t(gettext('Live test successful: device created or updated.'));
    } else {
      const noun = this.t(this.nounOf(api));
      const deviceId = first?.sourceId;
      if (id && deviceId) {
        text = this.t(gettext('Live test successful: created {{noun}} {{id}} on device {{deviceId}}{{externalId}}.'), { noun, id, deviceId, externalId });
      } else if (deviceId) {
        text = this.t(gettext('Live test successful: created {{noun}} on device {{deviceId}}{{externalId}}.'), { noun, deviceId, externalId });
      } else if (id) {
        text = this.t(gettext('Live test successful: created {{noun}} {{id}}.'), { noun, id });
      } else {
        text = this.t(gettext('Live test successful: created {{noun}}.'), { noun });
      }
    }

    const more = (result.requests?.length ?? 0) - 1;
    if (more > 0) {
      text += '\n' + (more === 1
        ? this.t(gettext('1 more request sent; see "Show Next Test Result".'))
        : this.t(gettext('{{count}} more requests sent; see "Show Next Test Result".'), { count: more }));
    }
    if (result.testDeviceId) {
      const testIdType = first?.externalIdType ? first.externalIdType + ' ' : '';
      const testDevice = result.testDeviceExternalId
        ? `${result.testDeviceId} (${testIdType}${result.testDeviceExternalId})`
        : result.testDeviceId;
      text += '\n' + (result.testDeviceCreated === false
        ? this.t(gettext('Reused test device {{testDevice}} from an earlier Live Test.'), { testDevice })
        : this.t(gettext('Test device {{testDevice}} created; remove it under Monitoring > Test device.'), { testDevice }));
      text += '\n' + this.t(gettext('Note: the Live Test overrides the device type with "d11r_testDevice" so that test devices can be told apart from productive devices; the type from your mapping is not applied.'));
    }
    return text;
  }

  /** An outbound Live Test publishes to the broker, or calls a microservice for a custom route; it creates nothing in Cumulocity. */
  private describePublishResult(result: TestResult): string {
    const requests = result.requests ?? [];
    // Custom routing calls a microservice of the tenant; nothing is published to a broker.
    if (requests.length > 0 && requests.every(r => r.api === 'CUSTOM')) {
      const calls = requests.map(r => `${r.method ?? 'POST'} ${r.pathCumulocity ?? ''}`.trim()).join(', ');
      return this.t(gettext('Live test successful: called the microservice route {{calls}}. The answer is shown as the response.'), { calls });
    }
    const topic = requests[0]?.publishTopic;
    let text: string;
    if (requests.length === 1) {
      text = topic
        ? this.t(gettext('Live test successful: published 1 message to topic {{topic}}.'), { topic })
        : this.t(gettext('Live test successful: published 1 message.'));
    } else {
      text = this.t(gettext('Live test successful: published {{count}} messages; see "Show Next Test Result".'),
        { count: requests.length });
    }
    const connectors = (result.publishedConnectors ?? []).join(', ');
    if (connectors) {
      text += '\n' + this.t(gettext('Published through connector(s): {{connectors}}.'), { connectors });
    }
    if (this.connectorsUnsaved()) {
      text += '\n' + this.t(gettext('Live Test uses the saved connector selection; your unsaved changes in the Connector tab are not applied. Save to apply them.'));
    }
    return text;
  }

  /** The (translatable) noun for the kind of object a request creates. */
  private nounOf(api: string): string {
    switch (api) {
      case 'ALARM': return gettext('alarm');
      case 'EVENT': return gettext('event');
      case 'MEASUREMENT': return gettext('measurement');
      case 'OPERATION': return gettext('operation');
      default: return gettext('object');
    }
  }

  private tryParse(value: string): unknown {
    try {
      return JSON.parse(value);
    } catch {
      return undefined;
    }
  }

  private async handleError(message: string, error: unknown): Promise<void> {
    const errorMsg = this.extractErrorMessage(error);
    const translated = this.t(message);
    this.alertService.danger(errorMsg ? `${translated}: ${errorMsg}` : translated);
  }

  private showConfirmation(title: string, message: string, labels: { ok: string; cancel: string }): Promise<boolean> {
    const modalRef = this.bsModalService.show(ConfirmationModalComponent, { initialState: { title, message, labels } });
    return firstValueFrom(modalRef.content.closeSubject);
  }

  private extractErrorMessage(error: unknown): string {
    if (error instanceof Error) {
      return error.message;
    }
    return String(error || '');
  }

  private parseJsonContent(content: Content): Template | null | undefined {
    if ('text' in content && content.text) {
      try {
        return JSON.parse(content.text);
      } catch {
        return null;
      }
    }
    return content['json'];
  }

  /** Error / warning counts for the console header, so they show even while it is collapsed. */
  get logCounts(): { errors: number; warnings: number } {
    const logs = this.testingModel?.logs ?? [];
    let errors = 0;
    let warnings = 0;
    for (const line of logs) {
      const level = this.getLogLevel(line);
      if (level === 'error') errors++;
      else if (level === 'warn') warnings++;
    }
    return { errors, warnings };
  }

  /**
   * Splits a raw console line into level, a short tag and the message. The backend prefixes lines
   * with their origin ("JS WARN: ", "WARNING: ", ...); showing that prefix on every line is noise
   * and the colour alone is no use to colour-blind users, so the level becomes a fixed-width tag.
   */
  toLogEntry(line: string): { level: string; tag: string; text: string } {
    const level = this.getLogLevel(line);
    const tags: Record<string, string> = { error: 'ERROR', warn: 'WARN', debug: 'DEBUG', info: 'INFO', log: 'LOG' };
    const text = line.replace(/^(JS ERROR|JS WARN|JS DEBUG|JS LOG|ERROR|WARNING|INFO)(:\s?|\s)/, '');
    return { level, tag: tags[level], text };
  }

  async copyConsole(): Promise<void> {
    try {
      await navigator.clipboard.writeText((this.testingModel.logs ?? []).join('\n'));
      this.alertService.info(gettext('Console output copied to clipboard.'));
    } catch {
      this.alertService.warning(gettext('Could not copy the console output. Select the text and copy it manually.'));
    }
  }

  getLogLevel(line: string): string {
    if (line.startsWith('ERROR:') || line.startsWith('JS ERROR:')) return 'error';
    if (line.startsWith('JS WARN:') || line.startsWith('WARNING:')) return 'warn';
    if (line.startsWith('JS DEBUG:')) return 'debug';
    if (line.startsWith('INFO')) return 'info';
    return 'log';
  }

  private extractTopicSample(contentAsJson: Template | null | undefined): string {
    if (!contentAsJson?.[MappingTokens.TOPIC_LEVEL] || !Array.isArray(contentAsJson[MappingTokens.TOPIC_LEVEL])) {
      return '';
    }

    return contentAsJson[MappingTokens.TOPIC_LEVEL]
      .filter(item => item !== undefined && item !== null)
      .join('/');
  }
}