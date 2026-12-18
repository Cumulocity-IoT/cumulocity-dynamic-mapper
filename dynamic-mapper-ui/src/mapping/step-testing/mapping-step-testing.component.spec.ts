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

import { NO_ERRORS_SCHEMA } from '@angular/core';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { AlertService } from '@c8y/ngx-components';
import { TranslateService } from '@ngx-translate/core';
import { BsModalService } from 'ngx-bootstrap/modal';
import { of, ReplaySubject } from 'rxjs';
import { MappingStepTestingComponent } from './mapping-step-testing.component';
import { TestingService } from '../core/testing.service';
import { Direction, Mapping, MappingType, Qos, StepperConfiguration, TransformationType } from '../../shared';
import { DynamicMapperRequest, TestContext, TestResult } from '../../shared/mapping/processor/processor.model';

/**
 * Unit tests for the "device does not exist" confirmation in {@link MappingStepTestingComponent}.
 *
 * The backend reports a missing device as a warning (flow / extension mappings, no request is
 * produced) or as an error (substitution mappings), always carrying the marker
 * "createNonExistingDevice is disabled". The dialog must open in both cases, and its wording must
 * make clear that a real send creates a real device while a dry run only assumes one.
 */
describe('MappingStepTestingComponent – device does not exist (Dry Run)', () => {
  const MARKER = 'Device with externalId \'x\' (type \'c8y_Serial\') not found in inventory and createNonExistingDevice is disabled';

  let component: MappingStepTestingComponent;
  let fixture: ComponentFixture<MappingStepTestingComponent>;
  let testingService: jasmine.SpyObj<TestingService>;
  let alertService: jasmine.SpyObj<AlertService>;
  let modalService: jasmine.SpyObj<BsModalService>;
  let answer: boolean;

  const buildMapping = (): Mapping => ({
    id: '1',
    identifier: 'm',
    name: 'm',
    direction: Direction.INBOUND,
    targetAPI: 'MEASUREMENT',
    mappingType: MappingType.JSON,
    transformationType: TransformationType.DEFAULT,
    substitutions: [],
    sourceTemplate: '{"a":1}',
    targetTemplate: '{}',
    mappingTopic: 'test/topic',
    mappingTopicSample: 'test/topic/sample',
    active: true,
    debug: false,
    tested: false,
    filterMapping: '',
    createNonExistingDevice: false,
    updateExistingDevice: false,
    useExternalId: true,
    externalIdType: 'c8y_Serial',
    supportsMessageContext: false,
    qos: Qos.AT_MOST_ONCE,
    lastUpdate: Date.now()
  });

  const notFoundAsWarning: TestResult = { success: true, requests: [], errors: [], warnings: [MARKER] };
  const notFoundAsError: TestResult = { success: false, requests: [], errors: [MARKER] };
  const ok: TestResult = { success: true, requests: [], errors: [], warnings: [] };

  /** The modal state the component passed to the n-th showConfirmation call. */
  const shownModal = (n = 0): { title: string; message: string; labels: { ok: string; cancel: string } } =>
    (modalService.show.calls.argsFor(n)[1] as any).initialState;

  beforeEach(async () => {
    answer = true;
    testingService = jasmine.createSpyObj('TestingService', ['testMapping', 'resetMockCache']);
    testingService.resetMockCache.and.resolveTo();
    alertService = jasmine.createSpyObj('AlertService', ['add', 'danger']);
    modalService = jasmine.createSpyObj('BsModalService', ['show']);
    modalService.show.and.callFake(() => ({ content: { closeSubject: of(answer) } }) as any);

    TestBed.overrideComponent(MappingStepTestingComponent, {
      set: { imports: [], providers: [], schemas: [NO_ERRORS_SCHEMA], template: '<div></div>' }
    });
    await TestBed.configureTestingModule({
      imports: [MappingStepTestingComponent],
      providers: [
        { provide: TestingService, useValue: testingService },
        { provide: AlertService, useValue: alertService },
        { provide: BsModalService, useValue: modalService },
        // The app's missing-translation handler returns the key with its {{placeholders}} filled; do the same.
        {
          provide: TranslateService,
          useValue: {
            instant: (key: string, params?: Record<string, unknown>) =>
              key.replace(/\{\{\s*(\w+)\s*\}\}/g, (_m: string, name: string) => String(params?.[name] ?? ''))
          }
        }
      ]
    }).compileComponents();

    fixture = TestBed.createComponent(MappingStepTestingComponent);
    component = fixture.componentInstance;
    fixture.componentRef.setInput('mapping', buildMapping());
    fixture.componentRef.setInput('stepperConfiguration', { persistence: 'create', direction: Direction.INBOUND } as StepperConfiguration);
    fixture.componentRef.setInput('updateTestingTemplate', new ReplaySubject<Mapping>(1));
    await component.ngOnInit();
  });

  // The step is OnPush. Results arrive after awaits, and the host pushes new test mappings with no event
  // in this view, so the step has to mark itself for checking.
  it('marks itself for checking when a test run finishes', async () => {
    const markForCheck = spyOn(component['cdr'], 'markForCheck');
    testingService.testMapping.and.returnValue(Promise.resolve(ok));

    await component.onTestTransformation();

    expect(markForCheck).toHaveBeenCalled();
  });

  it('marks itself for checking when the host pushes a new test mapping', () => {
    const markForCheck = spyOn(component['cdr'], 'markForCheck');

    component.updateTestingTemplate().next(buildMapping());

    expect(markForCheck).toHaveBeenCalled();
  });

  it('opens the dialog for a missing device reported as a WARNING (Dry Run) and offers to assume it exists', async () => {
    testingService.testMapping.and.returnValues(Promise.resolve(notFoundAsWarning), Promise.resolve(ok));

    await component.onTestTransformation();

    expect(modalService.show).toHaveBeenCalledTimes(1);
    expect(shownModal().message).toContain('assume for this test that the device exists');
    expect(shownModal().labels.ok).toBe('Assume device exists');
  });

  it('opens the dialog for a missing device reported as an ERROR (substitution mappings)', async () => {
    testingService.testMapping.and.returnValues(Promise.resolve(notFoundAsError), Promise.resolve(ok));

    await component.onTestTransformation();

    expect(modalService.show).toHaveBeenCalledTimes(1);
    expect(shownModal().labels.ok).toBe('Assume device exists');
  });

  it('on confirm, re-runs the test with createNonExistingDevice = true', async () => {
    testingService.testMapping.and.returnValues(Promise.resolve(notFoundAsError), Promise.resolve(ok));

    await component.onTestTransformation();

    expect(testingService.testMapping).toHaveBeenCalledTimes(2);
    const first = testingService.testMapping.calls.argsFor(0)[0] as TestContext;
    const second = testingService.testMapping.calls.argsFor(1)[0] as TestContext;
    expect(first.send).toBeFalse();
    expect(second.send).toBeFalse();
    expect(second.mapping.createNonExistingDevice).toBeTrue();
  });

  it('a Live Test never offers to create a real device, it just reports the failure', async () => {
    testingService.testMapping.and.returnValue(Promise.resolve(notFoundAsError));

    await component.onSendTest();

    expect(modalService.show).not.toHaveBeenCalled();
    expect(testingService.testMapping).toHaveBeenCalledTimes(1);
    expect(component.testMapping.createNonExistingDevice).toBeFalse();
    expect(component.testingModel.logs).toContain(`ERROR: ${MARKER}`);
  });

  it('does not send a createTestDevice flag any more: a Live Test always uses a test device', async () => {
    testingService.testMapping.and.returnValue(Promise.resolve(ok));

    await component.onSendTest();

    const sent = testingService.testMapping.calls.argsFor(0)[0] as TestContext;
    expect(sent.send).toBeTrue();
    expect('createTestDevice' in sent).toBeFalse();
  });

  it('on cancel, does not re-run and keeps the error visible in the console', async () => {
    answer = false;
    testingService.testMapping.and.returnValue(Promise.resolve(notFoundAsError));

    await component.onTestTransformation();

    expect(testingService.testMapping).toHaveBeenCalledTimes(1);
    expect(component.testMapping.createNonExistingDevice).toBeFalse();
    expect(component.testingModel.logs).toContain(`ERROR: ${MARKER}`);
  });

  it('does not open the dialog when createNonExistingDevice is already enabled (it could not fix the failure)', async () => {
    component.testMapping.createNonExistingDevice = true;
    testingService.testMapping.and.returnValue(Promise.resolve(notFoundAsError));

    await component.onTestTransformation();

    expect(modalService.show).not.toHaveBeenCalled();
    expect(testingService.testMapping).toHaveBeenCalledTimes(1);
    expect(component.testingModel.logs).toContain(`ERROR: ${MARKER}`);
  });

  it('does not open the dialog when the result does not mention the marker', async () => {
    testingService.testMapping.and.returnValue(
      Promise.resolve({ success: false, requests: [], errors: ['some other failure'] } as TestResult));

    await component.onTestTransformation();

    expect(modalService.show).not.toHaveBeenCalled();
    expect(testingService.testMapping).toHaveBeenCalledTimes(1);
    expect(component.testingModel.logs).toContain('ERROR: some other failure');
  });

  it('does not open the dialog for a clean result', async () => {
    testingService.testMapping.and.returnValue(Promise.resolve(ok));

    await component.onTestTransformation();

    expect(modalService.show).not.toHaveBeenCalled();
  });

  describe('describeSendResult', () => {
    const sent = (req: Partial<DynamicMapperRequest>, extra: Partial<TestResult> = {}): TestResult => ({
      success: true, errors: [], requests: [req as DynamicMapperRequest], ...extra
    });

    it('names the created alarm and the device it belongs to', () => {
      const text = component.describeSendResult(sent({
        api: 'ALARM', sourceId: '491713288', externalIdType: 'c8y_Serial', externalId: '862524060507262',
        response: '{"id":"1684457"}'
      }));
      expect(text).toBe('Live test successful: created alarm 1684457 on device 491713288 (c8y_Serial 862524060507262).');
    });

    it('describes an inventory send as the device itself', () => {
      const text = component.describeSendResult(sent({
        api: 'INVENTORY', externalIdType: 'c8y_Serial', externalId: '862', response: { id: '491713288' }
      }));
      expect(text).toBe('Live test successful: device 491713288 (c8y_Serial 862) created or updated.');
    });

    it('still reads well when the response carries no id', () => {
      const text = component.describeSendResult(sent({ api: 'MEASUREMENT', sourceId: '42' }));
      expect(text).toBe('Live test successful: created measurement on device 42.');
    });

    it('mentions further requests and the test device', () => {
      const result = sent({ api: 'EVENT', sourceId: '7', response: { id: '9' } },
        { testDeviceId: '7', testDeviceCreated: true, testDeviceExternalId: 'd11r_liveTest_abc' });
      result.requests.push({ api: 'EVENT' } as DynamicMapperRequest);
      const text = component.describeSendResult(result);
      expect(text).toContain('created event 9 on device 7');
      expect(text).toContain('1 more request sent');
      expect(text).toContain('Test device 7 (d11r_liveTest_abc) created; remove it under Monitoring > Test device.');
    });

    it('says a test device was reused from an earlier Live Test, with its prefixed external ID', () => {
      const text = component.describeSendResult(sent(
        { api: 'ALARM', sourceId: '491713288', externalIdType: 'c8y_Serial', response: { id: '1' } },
        { testDeviceId: '491713288', testDeviceCreated: false, testDeviceExternalId: 'd11r_liveTest_862' }));
      expect(text).toContain('Reused test device 491713288 (c8y_Serial d11r_liveTest_862) from an earlier Live Test.');
    });

    it('warns that the device type is replaced by d11r_testDevice', () => {
      const text = component.describeSendResult(sent(
        { api: 'MEASUREMENT', sourceId: '7', response: { id: '1' } },
        { testDeviceId: '7', testDeviceCreated: true, testDeviceExternalId: 'd11r_liveTest_abc' }));
      expect(text).toContain('overrides the device type with "d11r_testDevice"');
    });
  });

  describe('describeSendResult for an outbound Live Test', () => {
    const published = (extra: Partial<TestResult> = {}): TestResult => ({
      success: true, errors: [], requests: [{ publishTopic: 'measurements/x' } as DynamicMapperRequest], ...extra
    });

    beforeEach(() => {
      component.mapping().direction = Direction.OUTBOUND;
    });

    it('says a custom route called the microservice, not that a message was published', () => {
      const text = component.describeSendResult({
        success: true, errors: [],
        requests: [{ api: 'CUSTOM', method: 'POST', pathCumulocity: '/service/my-processor/execute' } as DynamicMapperRequest]
      });
      expect(text).toBe('Live test successful: called the microservice route POST /service/my-processor/execute. '
        + 'The answer is shown as the response.');
    });

    it('names the connectors the message went through', () => {
      const text = component.describeSendResult(published({ publishedConnectors: ['Hive', 'Remote Pulsar'] }));
      expect(text).toBe('Live test successful: published 1 message to topic measurements/x.\n'
        + 'Published through connector(s): Hive, Remote Pulsar.');
    });

    it('warns that unsaved connector changes were not applied', () => {
      fixture.componentRef.setInput('connectorsUnsaved', true);
      const text = component.describeSendResult(published({ publishedConnectors: ['Hive'] }));
      expect(text).toContain('unsaved changes in the Connector tab are not applied');
    });

    it('stays silent about the connector selection when it is saved', () => {
      fixture.componentRef.setInput('connectorsUnsaved', false);
      expect(component.describeSendResult(published())).not.toContain('Connector tab');
    });
  });

  describe('the "assume device exists" choice is per run', () => {
    it('is not written into testMapping, so it does not stick', async () => {
      testingService.testMapping.and.returnValues(Promise.resolve(notFoundAsError), Promise.resolve(ok));

      await component.onTestTransformation();

      expect(component.testMapping.createNonExistingDevice).toBeFalse();
    });

    it('asks again on the next Dry Run, and a Live Test never carries it', async () => {
      testingService.testMapping.and.returnValues(
        Promise.resolve(notFoundAsError), Promise.resolve(ok), // first Dry Run: asked, confirmed, re-run
        Promise.resolve(notFoundAsError), Promise.resolve(ok), // second Dry Run: asked again
        Promise.resolve(ok)); // Live Test

      await component.onTestTransformation();
      await component.onResetTransformation();
      await component.onTestTransformation();
      expect(modalService.show).toHaveBeenCalledTimes(2);

      await component.onSendTest();
      const live = testingService.testMapping.calls.mostRecent().args[0] as TestContext;
      expect(live.send).toBeTrue();
      expect(live.mapping.createNonExistingDevice).toBeFalse();
    });
  });

  describe('Live Test availability', () => {
    beforeEach(() => {
      component.stepperConfiguration().allowTestSending = true;
      component.testMapping.useExternalId = true;
    });

    it('is available without a Dry Run, so a mapping that enriches from the inventory can be Live Tested', () => {
      expect(component.testingModel.results.length).toBe(0);
      expect(component.liveTestDisabledReason).toBeUndefined();
      expect(component.disableTestSending()).toBeFalse();
    });

    it('explains that the mapping must use an external ID', () => {
      component.testMapping.useExternalId = false;

      expect(component.liveTestDisabledReason).toContain('external ID');
    });

    it('explains when sending is not allowed for the payload/transformation combination', () => {
      component.stepperConfiguration().allowTestSending = false;

      expect(component.liveTestDisabledReason).toContain('not available');
    });

    it('tells the user how to get the Dry Run button back', () => {
      expect(component.dryRunTitle).toContain('without writing anything');
      component.testingModel.results = [{ api: 'ALARM' } as DynamicMapperRequest];
      expect(component.dryRunTitle).toContain('Reset Dry Run');
    });
  });

  describe('running state', () => {
    it('marks which button is running and clears it afterwards', async () => {
      let release!: (r: TestResult) => void;
      testingService.testMapping.and.returnValue(new Promise<TestResult>(resolve => (release = resolve)));

      const running = component.onSendTest();
      expect(component.isLoading).toBeTrue();
      expect(component.runningTest).toBe('liveTest');

      release(ok);
      await running;
      expect(component.isLoading).toBeFalse();
      expect(component.runningTest).toBeUndefined();
    });

    it('reports a failing request as an alert instead of opening a dialog', async () => {
      testingService.testMapping.and.rejectWith(new Error('boom'));

      await component.onTestTransformation();

      expect(alertService.danger).toHaveBeenCalledWith('Test execution failed: boom');
      expect(modalService.show).not.toHaveBeenCalled();
      expect(component.isLoading).toBeFalse();
    });
  });

  describe('help texts', () => {
    it('describe the broker for an outbound mapping and the test device for an inbound one', () => {
      expect(component.testHelpText).toContain('test device');
      expect(component.liveTestTitle).toContain('test device');

      component.mapping().direction = Direction.OUTBOUND;
      expect(component.testHelpText).toContain('connected broker');
      expect(component.testHelpText).not.toContain('d11r_liveTest_');
      expect(component.liveTestTitle).toContain('broker');
    });
  });

  describe('behaviour around the buttons', () => {
    it('shows an explanation instead of dead buttons when neither test is permitted', () => {
      component.stepperConfiguration().allowTestTransformation = false;
      component.stepperConfiguration().allowTestSending = false;
      expect(component.testingUnavailable).toBeTrue();

      component.stepperConfiguration().allowTestTransformation = true;
      expect(component.testingUnavailable).toBeFalse();
    });

    it('steps through the results, skips hidden ones and wraps around', () => {
      component.testingModel.results = [
        { api: 'ALARM', request: {} },
        { api: 'ALARM', request: {}, hidden: true },
        { api: 'ALARM', request: {} }
      ] as DynamicMapperRequest[];
      component.selectedResult$.next(0);

      component.onNextTestResult();
      expect(component.selectedResult$.getValue()).toBe(2); // 1 is hidden

      component.onNextTestResult();
      expect(component.selectedResult$.getValue()).toBe(0); // wrapped
    });

    it('Reset Dry Run clears the results and the mock, so the Dry Run is available again', async () => {
      testingService.testMapping.and.returnValue(Promise.resolve({
        ...ok, requests: [{ api: 'ALARM', request: '{}' } as DynamicMapperRequest]
      }));
      await component.onTestTransformation();
      expect(component.testingModel.results.length).toBe(1);
      testingService.resetMockCache.calls.reset();

      await component.onResetTransformation();

      expect(component.testingModel.results).toEqual([]);
      expect(testingService.resetMockCache).toHaveBeenCalledTimes(1);
    });

    it('opening the step reports a failing mock reset instead of failing silently', async () => {
      testingService.resetMockCache.and.rejectWith(new Error('no connection'));

      await component.ngOnInit();

      expect(alertService.danger).toHaveBeenCalledWith('Failed to clear cache: no connection');
    });

    it('a successful Live Test logs what was created without an alert', async () => {
      testingService.testMapping.and.returnValue(Promise.resolve({
        success: true, errors: [], warnings: [],
        requests: [{ api: 'ALARM', sourceId: '4711', response: '{"id":"99"}' } as DynamicMapperRequest]
      }));

      await component.onSendTest();

      expect(alertService.add).not.toHaveBeenCalled();
      expect(component.testingModel.logs?.some(l => l.startsWith('INFO ') && l.includes('created alarm 99 on device 4711'))).toBeTrue();
    });

    it('a repeated Live Test lists its result once, and a Dry Run after it does not show the Live Test result', async () => {
      testingService.testMapping.and.returnValue(Promise.resolve({
        success: true, errors: [], warnings: [], logs: ['LOG from the function'],
        requests: [{ api: 'ALARM', sourceId: '4711', response: '{"id":"99"}' } as DynamicMapperRequest]
      }));
      const created = (): number =>
        component.testingModel.logs?.filter(l => l.includes('created alarm 99 on device 4711')).length ?? 0;

      await component.onSendTest();
      await component.onSendTest();

      expect(created()).toBe(1);

      await component.onTestTransformation();

      expect(created()).toBe(0);
    });

    it('a Live Test that produced no request says nothing was sent instead of claiming a creation', async () => {
      testingService.testMapping.and.returnValue(Promise.resolve(ok));

      await component.onSendTest();

      expect(alertService.add).not.toHaveBeenCalled();
      expect(component.testingModel.logs?.some(l => l.includes('created'))).toBeFalse();
      expect(component.testingModel.logs).toContain('INFO The mapping produced no request, so nothing was sent.');
    });

    it('a repeated run lists the "not a JSON object" note once', async () => {
      testingService.testMapping.and.returnValue(Promise.resolve({
        success: true, errors: [], warnings: [],
        requests: [{ api: 'OPERATION', request: 'AT+X$', publishTopic: 'command/x' } as DynamicMapperRequest]
      }));

      await component.onTestTransformation();
      await component.onSendTest();

      const notes = component.testingModel.logs?.filter(l => l.includes('is not a JSON object')) ?? [];
      expect(notes.length).toBe(1);
    });

    it('a Live Test after a Dry Run drops the "No response in test mode" hint', async () => {
      const publish = {
        success: true, errors: [], warnings: [],
        requests: [{ api: 'OPERATION', request: { a: 1 }, publishTopic: 'command/x' } as DynamicMapperRequest]
      };
      testingService.testMapping.and.returnValue(Promise.resolve(publish));

      await component.onTestTransformation();
      expect(component.testingModel.logs?.some(l => l.includes('No response in test mode'))).toBeTrue();

      await component.onSendTest();
      expect(component.testingModel.logs?.some(l => l.includes('No response in test mode'))).toBeFalse();
    });

    it('expands a collapsed console when a run wrote to it', async () => {
      testingService.testMapping.and.returnValue(Promise.resolve(ok));
      component.showConsole = false;

      await component.onTestTransformation();

      expect(component.showConsole).toBeTrue();
    });

    it('expands a collapsed console for a Dry Run whose only line is the test-mode note', async () => {
      testingService.testMapping.and.returnValue(Promise.resolve({
        success: true, errors: [], warnings: [],
        requests: [{ api: 'MEASUREMENT', request: { a: 1 } } as DynamicMapperRequest]
      }));
      component.showConsole = false;

      await component.onTestTransformation();

      expect(component.showConsole).toBeTrue();
    });

    it('a Dry Run without a request explains the empty result in the console', async () => {
      testingService.testMapping.and.returnValue(Promise.resolve(ok));

      await component.onTestTransformation();

      expect(alertService.add).not.toHaveBeenCalled();
      expect(component.testingModel.logs).toContain('INFO The mapping produced no request for this payload.');
    });

    it('editing the payload discards the result of the previous payload and re-enables Dry Run', async () => {
      testingService.testMapping.and.returnValue(Promise.resolve({
        success: true, errors: [], warnings: [],
        requests: [{ api: 'ALARM', request: '{}' } as DynamicMapperRequest]
      }));
      await component.onTestTransformation();
      expect(component.testingModel.results.length).toBe(1);

      component.onSourceTemplateChanged({ updatedContent: { json: { a: 2 } } } as any);

      expect(component.testingModel.results.length).toBe(0);
      expect(component.selectedResult$.getValue()).toBe(-1);
    });

    it('a change event that is no edit keeps the shown result', async () => {
      testingService.testMapping.and.returnValue(Promise.resolve({
        success: true, errors: [], warnings: [],
        requests: [{ api: 'ALARM', request: '{}' } as DynamicMapperRequest]
      }));
      await component.onTestTransformation();

      component.onSourceTemplateChanged({ updatedContent: { json: { a: 1 } } } as any);

      expect(component.testingModel.results.length).toBe(1);
    });

    it('a Dry Run raises no success alert', async () => {
      testingService.testMapping.and.returnValue(Promise.resolve(ok));

      await component.onTestTransformation();

      expect(alertService.add).not.toHaveBeenCalled();
    });

    it('counts errors and warnings for the console header, whatever the prefix style', () => {
      component.testingModel.logs = ['ERROR: a', 'JS ERROR: b', 'WARNING: c', 'INFO d', 'LOG e'];

      expect(component.logCounts.errors).toBe(2);
      expect(component.logCounts.warnings).toBe(1);
    });
  });

  describe('translation', () => {
    it('sends every user-facing message through the TranslateService, with its placeholders as parameters', () => {
      const translate = TestBed.inject(TranslateService);
      const instant = spyOn(translate, 'instant').and.callFake((key: string) => `<${key}>`);

      const text = component.describeSendResult({
        success: true, errors: [], warnings: [],
        requests: [{ api: 'ALARM', sourceId: '4711', response: { id: '99' } } as DynamicMapperRequest]
      });

      expect(text).toBe('<Live test successful: created {{noun}} {{id}} on device {{deviceId}}{{externalId}}.>');
      expect(instant).toHaveBeenCalledWith(
        'Live test successful: created {{noun}} {{id}} on device {{deviceId}}{{externalId}}.',
        jasmine.objectContaining({ noun: '<alarm>', id: '99', deviceId: '4711' }));
    });

    it('translates the title and text of an error alert but keeps the technical reason as is', async () => {
      const translate = TestBed.inject(TranslateService);
      spyOn(translate, 'instant').and.callFake((key: string) => `<${key}>`);
      testingService.testMapping.and.rejectWith(new Error('boom'));

      await component.onTestTransformation();

      expect(alertService.danger).toHaveBeenCalledWith('<Test execution failed>: boom');
    });
  });
  describe('failures', () => {
    const failed = (errors: string[], extra: Partial<TestResult> = {}): TestResult =>
      ({ success: false, requests: [], errors, warnings: [], ...extra });

    it('a failed Dry Run logs the error to the console without an alert', async () => {
      testingService.testMapping.and.returnValue(Promise.resolve(failed(['Error evaluating $.temp'])));

      await component.onTestTransformation();

      expect(alertService.add).not.toHaveBeenCalled();
      expect(component.testingModel.logs).toContain('ERROR: Error evaluating $.temp');
    });

    it('a failed Live Test logs every error to the console without an alert', async () => {
      testingService.testMapping.and.returnValue(Promise.resolve(failed(['first', 'second', 'third'])));

      await component.onSendTest();

      expect(alertService.add).not.toHaveBeenCalled();
      expect(component.testingModel.logs).toContain('ERROR: first');
    });

    it('a request that is not JSON no longer discards the result: it is shown as text with a note', async () => {
      testingService.testMapping.and.returnValue(Promise.resolve({
        success: true, errors: [], warnings: [],
        requests: [{ api: 'MEASUREMENT', request: 'temp;21.5\n', response: undefined } as DynamicMapperRequest]
      }));

      await component.onTestTransformation();

      expect(alertService.danger).not.toHaveBeenCalled();
      expect(component.testingModel.results.length).toBe(1);
      expect(component.testingModel.request as unknown).toEqual({ payload: 'temp;21.5\n' });
      expect(component.testingModel.logs).toContain(
        'INFO A request or response is not a JSON object, so it is shown as text under "payload".');
    });

    it('a JSON request is parsed as before, without the note', async () => {
      testingService.testMapping.and.returnValue(Promise.resolve({
        success: true, errors: [], warnings: [],
        requests: [{ api: 'ALARM', request: '{"b":1,"a":2}' } as DynamicMapperRequest]
      }));

      await component.onTestTransformation();

      expect(component.testingModel.request as unknown).toEqual({ a: 2, b: 1 });
      expect(component.testingModel.logs?.some(l => l.includes('not a JSON object'))).toBeFalse();
    });

    it('a Live Test that succeeded with warnings keeps them in the console without an alert', async () => {
      testingService.testMapping.and.returnValue(Promise.resolve({
        success: true, errors: [], warnings: ["Connector 'A' was skipped: it is not connected."],
        requests: [{ api: 'ALARM', sourceId: '4711', response: '{"id":"99"}' } as DynamicMapperRequest]
      }));

      await component.onSendTest();

      expect(alertService.add).not.toHaveBeenCalled();
      expect(component.testingModel.logs).toContain("WARNING: Connector 'A' was skipped: it is not connected.");
    });
  });

  describe('outbound Live Test result', () => {
    beforeEach(() => {
      component.mapping().direction = Direction.OUTBOUND;
    });

    it('says what was published instead of claiming an object was created', () => {
      const text = component.describeSendResult({
        success: true, errors: [], warnings: [],
        requests: [{ api: 'ALARM', publishTopic: 'out/alarm/4711', sourceId: '4711' } as DynamicMapperRequest]
      });
      expect(text).toBe('Live test successful: published 1 message to topic out/alarm/4711.');
    });

    it('counts several messages', () => {
      const text = component.describeSendResult({
        success: true, errors: [], warnings: [],
        requests: [{ api: 'ALARM' } as DynamicMapperRequest, { api: 'ALARM' } as DynamicMapperRequest]
      });
      expect(text).toBe('Live test successful: published 2 messages; see "Show Next Test Result".');
    });
  });

  describe('payload sync with the mapping being edited', () => {
    // Regression: running a test used to rewrite mapping.sourceTemplate and push the payload back
    // to the host, so the editor reported "unsaved changes" for a mapping nobody had edited.
    let emitted: any[];
    let originalSource: string;

    beforeEach(() => {
      emitted = [];
      component.sourceTemplateChanged.subscribe(v => emitted.push(v));
      originalSource = component.mapping().sourceTemplate;
    });

    it('running a Dry Run leaves the mapping and the host untouched', async () => {
      testingService.testMapping.and.returnValue(Promise.resolve(ok));

      await component.onTestTransformation();

      expect(component.mapping().sourceTemplate).toBe(originalSource);
      expect(emitted).toEqual([]);
    });

    it('Reset leaves the mapping and the host untouched', async () => {
      await component.onResetTransformation();

      expect(component.mapping().sourceTemplate).toBe(originalSource);
      expect(emitted).toEqual([]);
    });

    it('the test still runs with the payload shown in the editor', async () => {
      testingService.testMapping.and.returnValue(Promise.resolve(ok));

      await component.onTestTransformation();

      const ctx = testingService.testMapping.calls.mostRecent().args[0];
      expect(JSON.parse(ctx.mapping.sourceTemplate)).toEqual({ a: 1 });
    });

    it('a payload the user really edited is announced to the host, which owns the mapping', () => {
      component.onSourceTemplateChanged({ updatedContent: { json: { a: 2 } } } as any);

      expect(emitted).toEqual([{ a: 2 }]);
      expect(component.mapping().sourceTemplate).toBe(originalSource); // the step never writes the mapping
    });

    it('a change event that only re-serializes the same payload is not an edit', () => {
      component.onSourceTemplateChanged({ updatedContent: { text: '{ "a": 1 }' } } as any);

      expect(component.mapping().sourceTemplate).toBe(originalSource);
      expect(emitted).toEqual([]);
    });

    it('key order alone does not count as an edit', () => {
      component.onSourceTemplateChanged({ updatedContent: { json: { b: 1, a: 1 } } } as any);
      emitted.length = 0;

      component.onSourceTemplateChanged({ updatedContent: { json: { a: 1, b: 1 } } } as any);

      expect(emitted).toEqual([]);
    });
  });
});
