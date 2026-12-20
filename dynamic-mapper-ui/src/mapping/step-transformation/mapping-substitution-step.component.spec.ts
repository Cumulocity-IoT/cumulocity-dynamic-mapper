/*
 * Copyright (c) 2022-2026 Cumulocity GmbH.
 *
 * SPDX-License-Identifier: Apache-2.0
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *       http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 *
 *  @authors Christof Strack, Stefan Witschel
 *
 */

import '../../shared';
import { MappingSubstitutionStepComponent, firstLeafPath } from './mapping-substitution-step.component';
import { SubstitutionManagementService } from '../service/substitution-management.service';
import { RepairStrategy, Substitution } from '../../shared';
import { interpolateMessage } from '../../shared/testing/translate-stub';

describe('MappingSubstitutionStepComponent showExpandArrayHint', () => {
  // The getter only reads substitutionModel, so no TestBed (and no CoreModule DI graph) is needed.
  const hintFor = (substitutionModel: any): boolean => {
    const component = Object.create(MappingSubstitutionStepComponent.prototype);
    component.substitutionModel = substitutionModel;
    return component.showExpandArrayHint;
  };

  it('is shown when the source expression yields an array and expand-as-array is off', () => {
    expect(hintFor({ sourceExpression: { resultType: 'Array' }, expandArray: false })).toBeTrue();
    expect(hintFor({ sourceExpression: { resultType: 'Array' } })).toBeTrue();
  });

  it('is hidden while the expression is invalid, as the field error takes its place', () => {
    expect(hintFor({ sourceExpression: { resultType: 'Array', valid: false } })).toBeFalse();
    expect(hintFor({ sourceExpression: { resultType: 'Array', valid: true } })).toBeTrue();
  });

  it('is hidden once expand-as-array is on', () => {
    expect(hintFor({ sourceExpression: { resultType: 'Array' }, expandArray: true })).toBeFalse();
  });

  it('is hidden for non-array results and before anything was evaluated', () => {
    expect(hintFor({ sourceExpression: { resultType: 'String' } })).toBeFalse();
    expect(hintFor({})).toBeFalse();
    expect(hintFor(undefined)).toBeFalse();
  });
});

describe('MappingSubstitutionStepComponent tree link of the expression fields', () => {
  let step: any;
  let sourceEditor: jasmine.SpyObj<any>;
  let targetEditor: jasmine.SpyObj<any>;
  let controls: Record<string, any>;

  beforeEach(() => {
    step = Object.create(MappingSubstitutionStepComponent.prototype);
    sourceEditor = jasmine.createSpyObj('source', ['clearSelection']);
    targetEditor = jasmine.createSpyObj('target', ['clearSelection']);
    controls = {
      pathSource: jasmine.createSpyObj('c', ['setValue', 'markAsPristine']),
      pathTarget: jasmine.createSpyObj('c', ['setValue', 'markAsPristine'])
    };
    step.substitutionFormly = { get: (key: string) => controls[key] };
    step.substitutionModel = {};
    step.editorSourceStepSubstitution = () => sourceEditor;
    step.editorTargetStepSubstitution = () => targetEditor;
    step.cdr = jasmine.createSpyObj('cdr', ['markForCheck']);
  });

  it('a node picked in a tree links its field, which stays pristine', () => {
    step.onSelectedPathSourceChanged('$.a');
    step.onSelectedPathTargetChanged('$.b');

    expect(step.sourceLinked).toBeTrue();
    expect(step.targetLinked).toBeTrue();
    expect(controls['pathSource'].markAsPristine).toHaveBeenCalled();
    expect(controls['pathTarget'].markAsPristine).toHaveBeenCalled();
  });

  it('a node picked after the user typed an expression is remembered, not written over the expression', () => {
    Object.assign(controls['pathSource'], { dirty: true, value: '$substring(' });

    step.onSelectedPathSourceChanged('quality');

    expect(step.pickedSourcePath).toBe('quality');
    expect(controls['pathSource'].setValue).not.toHaveBeenCalled();
    expect(step.sourceLinked).toBeFalsy();
  });

  it('a node picked in an empty typed field still links it', () => {
    Object.assign(controls['pathSource'], { dirty: true, value: '' });

    step.onSelectedPathSourceChanged('quality');

    expect(controls['pathSource'].setValue).toHaveBeenCalledWith('quality');
  });

  it('typing in a field removes its tint and its node highlight, and leaves the other field alone', () => {
    step.sourceLinked = true;
    step.targetLinked = true;

    step.onManualEdit('source');

    expect(step.sourceLinked).toBeFalse();
    expect(sourceEditor.clearSelection).toHaveBeenCalled();
    expect(step.targetLinked).toBeTrue();
    expect(targetEditor.clearSelection).not.toHaveBeenCalled();
  });

  it('typing in a field that is not linked does not touch the tree', () => {
    step.onManualEdit('target');

    expect(targetEditor.clearSelection).not.toHaveBeenCalled();
  });
});

describe('MappingSubstitutionStepComponent first source node', () => {
  let step: any;
  let editor: jasmine.SpyObj<any>;

  const arrange = (template: unknown, substitutions: unknown[] = [], config: any = {}) => {
    editor = jasmine.createSpyObj('editor', ['setSelectionToPath']);
    editor.setSelectionToPath.and.resolveTo();
    step = Object.create(MappingSubstitutionStepComponent.prototype);
    step.firstNodeHandled = false;
    step.selectedSubstitution = -1;
    step.mapping = () => ({ substitutions });
    step.sourceTemplate = () => template;
    step.stepperConfiguration = () => ({ showEditorSource: true, showCodeEditor: false, ...config });
    step.editorSourceStepSubstitution = () => editor;
    step.cdr = jasmine.createSpyObj('cdr', ['markForCheck']);
  };

  it('firstLeafPath goes down to the first value and skips helper nodes', () => {
    expect(firstLeafPath({ Temperature: { value: 110, unit: 'C' }, time: 't' })).toEqual(['Temperature', 'value']);
    expect(firstLeafPath({ _TOPIC_LEVEL_: ['a'], mea: [{ tid: 'x' }] })).toEqual(['mea', '0', 'tid']);
    expect(firstLeafPath({ empty: {}, list: [], txt: 'y' })).toEqual(['txt']);
    expect(firstLeafPath({ _TOPIC_LEVEL_: ['a'] })).toEqual(['_TOPIC_LEVEL_']);
    expect(firstLeafPath({})).toBeUndefined();
    expect(firstLeafPath([1, 2])).toBeUndefined();
    expect(firstLeafPath(undefined)).toBeUndefined();
  });

  it('picks the first value when no substitution exists', async () => {
    arrange({ Temperature: { value: 110, unit: 'C' }, time: 't' });
    await step.selectFirstSourceNode();
    expect(editor.setSelectionToPath).toHaveBeenCalledWith('Temperature.value');
  });

  it('waits for a template that arrives later, then picks once', async () => {
    arrange({});
    await step.selectFirstSourceNode();
    expect(editor.setSelectionToPath).not.toHaveBeenCalled();

    step.sourceTemplate = () => ({ a: 1 });
    await step.selectFirstSourceNode();
    await step.selectFirstSourceNode();
    expect(editor.setSelectionToPath).toHaveBeenCalledTimes(1);
  });

  it('does nothing once a substitution exists or in code mode', async () => {
    arrange({ a: 1 }, [{}]);
    await step.selectFirstSourceNode();
    arrange({ a: 1 }, [], { showCodeEditor: true });
    await step.selectFirstSourceNode();
    expect(editor.setSelectionToPath).not.toHaveBeenCalled();
  });
});

describe('MappingSubstitutionStepComponent new substitution resets the fields', () => {
  it('clears both expression controls with a value event, so the editors show the empty text', () => {
    const step: any = Object.create(MappingSubstitutionStepComponent.prototype);
    const controls: Record<string, jasmine.SpyObj<any>> = {
      pathSource: jasmine.createSpyObj('source', ['setValue', 'markAsPristine', 'markAsUntouched']),
      pathTarget: jasmine.createSpyObj('target', ['setValue', 'markAsPristine', 'markAsUntouched'])
    };
    step.substitutionFormly = { get: (key: string) => controls[key] };
    step.stepperConfiguration = () => ({});
    step.selectedSubstitution = 2;
    step.sourceLinked = true;
    step.targetLinked = true;
    step.splitView = () => undefined;
    step.editorSourceStepSubstitution = () => undefined;
    step.editorTargetStepSubstitution = () => undefined;

    step.cancelEditSubstitution();

    for (const control of Object.values(controls)) {
      expect(control.setValue).toHaveBeenCalledWith('');
      expect(control.markAsPristine).toHaveBeenCalled();
      expect(control.markAsUntouched).toHaveBeenCalled();
    }
    expect(step.selectedSubstitution).toBe(-1);
    expect(step.lastEvaluatedPath).toEqual({ source: '', target: '' });
    expect(step.sourceLinked).toBeFalse();
    expect(step.substitutionModel.pathSource).toBe('');
  });
});

describe('MappingSubstitutionStepComponent substitution changes', () => {
  const sub = (pathSource: string, pathTarget: string): Substitution => ({
    pathSource, pathTarget, repairStrategy: RepairStrategy.DEFAULT, expandArray: false
  });

  let step: any;
  let emitted: Substitution[][];
  let alertService: jasmine.SpyObj<any>;
  let refresh: jasmine.Spy;
  let mapping: any;

  beforeEach(() => {
    // The step is exercised without a TestBed (no CoreModule DI graph): only what the methods read is set.
    step = Object.create(MappingSubstitutionStepComponent.prototype);
    mapping = { substitutions: [sub('$.a', '$.tgtA'), sub('$.b', '$.tgtB')] };
    emitted = [];
    alertService = jasmine.createSpyObj('AlertService', ['info', 'warning']);
    refresh = jasmine.createSpy('refreshSubstitutionValidity');
    step.mapping = () => mapping;
    step.substitutionService = new SubstitutionManagementService();
    step.alertService = alertService;
    step.translateService = { instant: interpolateMessage };
    step.refreshSubstitutionValidity = refresh;
    step.substitutionsChange = { emit: (s: Substitution[]) => emitted.push(s) };
    step.selectedSubstitution = -1;
  });

  it('delete announces the remaining list without touching the mapping, then revalidates', () => {
    step.selectedSubstitution = 1;

    step.onDeleteSubstitution(0);

    expect(emitted.length).toBe(1);
    expect(emitted[0].map(s => s.pathSource)).toEqual(['$.b']);
    expect(mapping.substitutions.length).toBe(2); // the host applies the change
    expect(refresh).toHaveBeenCalledTimes(1);
    expect(step.selectedSubstitution).toBe(0); // a row above the selected one was removed
  });

  it('revalidates against the list that was just announced, not the input the host has not replaced yet', () => {
    step.onDeleteSubstitution(0);

    const checked = refresh.calls.mostRecent().args[0];
    expect(checked.substitutions.map((s: Substitution) => s.pathSource)).toEqual(['$.b']);
  });

  it('delete of an index outside the list announces nothing', () => {
    step.onDeleteSubstitution(7);

    expect(emitted).toEqual([]);
    expect(refresh).not.toHaveBeenCalled();
  });

  it('a replaced duplicate target is reported to the user', () => {
    step.substitutionModel = { pathSource: '$.new', pathTarget: '$.tgtA', sourceExpression: { valid: true }, targetExpression: { valid: true } };

    step.onAddSubstitution();

    expect(emitted[0].map(s => s.pathSource)).toEqual(['$.new', '$.b']);
    expect(alertService.info).toHaveBeenCalledWith(jasmine.stringContaining('Replaced substitution # 1'));
    expect(step.selectedSubstitution).toBe(-1);
  });

  it('adds the options chosen in the editor, then resets them for the next substitution', () => {
    step.substitutionModel = {
      pathSource: '$.new', pathTarget: '$.tgtNew', expandArray: true, repairStrategy: RepairStrategy.IGNORE,
      sourceExpression: { valid: true }, targetExpression: { valid: true }
    };

    step.onAddSubstitution();

    expect(emitted[0][2]).toEqual(jasmine.objectContaining({ expandArray: true, repairStrategy: RepairStrategy.IGNORE }));
    expect(step.substitutionModel.expandArray).toBeFalse();
    expect(step.substitutionModel.repairStrategy).toBe(RepairStrategy.DEFAULT);
  });

  it('save adds when no row is selected and updates when one is', () => {
    step.onAddSubstitution = jasmine.createSpy('add');
    step.onUpdateSubstitution = jasmine.createSpy('update');

    step.selectedSubstitution = -1;
    step.onSaveSubstitution();
    expect(step.onAddSubstitution).toHaveBeenCalledTimes(1);
    expect(step.onUpdateSubstitution).not.toHaveBeenCalled();

    step.selectedSubstitution = 1;
    step.onSaveSubstitution();
    expect(step.onUpdateSubstitution).toHaveBeenCalledTimes(1);
  });

  it('adding an invalid substitution announces nothing', () => {
    step.substitutionModel = { pathSource: '', pathTarget: '', sourceExpression: { valid: true }, targetExpression: { valid: true } };

    step.onAddSubstitution();

    expect(emitted).toEqual([]);
  });

  it('names the other row that already targets the form target, in add and edit mode', () => {
    step.substitutionModel = { pathSource: '$.new', pathTarget: '$.tgtA' };
    step.selectedSubstitution = -1;
    expect(step.takenTargetNumber()).toBe(1);

    step.selectedSubstitution = 0; // editing row 1 itself: not a collision
    expect(step.takenTargetNumber()).toBeUndefined();
    step.selectedSubstitution = 1; // editing row 2 onto row 1's target
    expect(step.takenTargetNumber()).toBe(1);

    step.substitutionModel = { pathSource: '$.new', pathTarget: '$.free' };
    expect(step.takenTargetNumber()).toBeUndefined();
  });

  it('update announces the list, then leaves edit mode', () => {
    step.selectedSubstitution = 0;
    step.substitutionModel = { pathSource: '$.a2', pathTarget: '$.tgtA2', sourceExpression: { valid: true }, targetExpression: { valid: true } };
    step.cancelEditSubstitution = jasmine.createSpy('cancelEditSubstitution');

    step.onUpdateSubstitution();

    expect(emitted[0][0]).toEqual(jasmine.objectContaining({ pathSource: '$.a2', pathTarget: '$.tgtA2' }));
    expect(step.cancelEditSubstitution).toHaveBeenCalled();
  });

  it('update with no selected row does nothing', () => {
    step.cancelEditSubstitution = jasmine.createSpy('cancelEditSubstitution');
    step.substitutionModel = { pathSource: 'x', pathTarget: 'y', sourceExpression: { valid: true }, targetExpression: { valid: true } };

    step.onUpdateSubstitution();

    expect(emitted).toEqual([]);
    expect(step.cancelEditSubstitution).not.toHaveBeenCalled();
  });
});

describe('MappingSubstitutionStepComponent async results (OnPush)', () => {
  let step: any;
  let markForCheck: jasmine.Spy;
  let stepperService: jasmine.SpyObj<any>;

  beforeEach(() => {
    // Exercised without a TestBed, like the specs above: only what the methods read is set.
    step = Object.create(MappingSubstitutionStepComponent.prototype);
    markForCheck = jasmine.createSpy('markForCheck');
    stepperService = jasmine.createSpyObj('MappingStepperService', [
      'evaluateSourceExpression', 'evaluateTargetExpression', 'setTargetCustomMessage'
    ]);
    const control = { setErrors: jasmine.createSpy('setErrors') };
    step.cdr = { markForCheck };
    step.stepperService = stepperService;
    step.translateService = { instant: interpolateMessage };
    step.substitutionFormly = { get: () => control };
    step.substitutionModel = { pathSource: '$.a', pathTarget: '$.b' };
  });

  // The evaluation runs after an await, from the debounced input or when the host selects a row, so no
  // event of this view marks the step; it has to mark itself, whether the evaluation succeeds or fails.
  it('marks itself for checking after a source expression is evaluated', async () => {
    stepperService.evaluateSourceExpression.and.resolveTo({ result: '1', resultType: 'Number', valid: true });
    await step.updateSourceExpressionResult('$.a');
    expect(markForCheck).toHaveBeenCalled();
  });

  it('marks itself for checking after a source expression fails', async () => {
    stepperService.evaluateSourceExpression.and.rejectWith(new Error('bad'));
    await step.updateSourceExpressionResult('$.a');
    expect(markForCheck).toHaveBeenCalled();
  });

  it('marks itself for checking after a target expression is evaluated', async () => {
    stepperService.evaluateTargetExpression.and.resolveTo({ result: '1', resultType: 'Number', valid: true });
    await step.updateTargetExpressionResult('$.b');
    expect(markForCheck).toHaveBeenCalled();
  });

  it('marks itself for checking after a target expression fails', async () => {
    stepperService.evaluateTargetExpression.and.rejectWith(new Error('bad'));
    await step.updateTargetExpressionResult('$.b');
    expect(markForCheck).toHaveBeenCalled();
  });
});

describe('MappingSubstitutionStepComponent editor options', () => {
  let step: any;

  beforeEach(() => {
    step = Object.create(MappingSubstitutionStepComponent.prototype);
    step.substitutionModel = { expandArray: false, repairStrategy: RepairStrategy.DEFAULT };
    step.translateService = { instant: (s: string) => s, getCurrentLang: () => 'en' };
    step.repairStrategyOptionsCache = new Map();
  });

  it('enabling expand as array resets an array-only repair strategy', () => {
    step.substitutionModel.repairStrategy = RepairStrategy.USE_FIRST_VALUE_OF_ARRAY;

    step.onExpandArrayChange(true);

    expect(step.substitutionModel.expandArray).toBeTrue();
    expect(step.substitutionModel.repairStrategy).toBe(RepairStrategy.DEFAULT);
  });

  it('enabling expand as array keeps any other repair strategy', () => {
    step.substitutionModel.repairStrategy = RepairStrategy.IGNORE;

    step.onExpandArrayChange(true);

    expect(step.substitutionModel.repairStrategy).toBe(RepairStrategy.IGNORE);
  });

  it('offers the array-only strategies only while expand as array is off', () => {
    const disabled = () => step.repairStrategyOptions().filter((o: any) => o.disabled).map((o: any) => o.value);

    expect(disabled()).toEqual([]);

    step.onExpandArrayChange(true);

    expect(disabled()).toEqual([RepairStrategy.USE_FIRST_VALUE_OF_ARRAY, RepairStrategy.USE_LAST_VALUE_OF_ARRAY]);
  });

  it('builds the repair strategy options once per language and expand setting', () => {
    expect(step.repairStrategyOptions()).toBe(step.repairStrategyOptions());

    const before = step.repairStrategyOptions();
    step.onExpandArrayChange(true);

    expect(step.repairStrategyOptions()).not.toBe(before);
    expect(step.repairStrategyOptions()).toBe(step.repairStrategyOptions());
  });

  describe('hasFieldError', () => {
    it('follows the flag the field wrapper shows the message with', () => {
      step.substitutionFormlyFieldsSource = [{ showError: false }];
      step.substitutionFormlyFieldsTarget = [{ showError: true }];

      expect(step.hasFieldError('pathSource')).toBeFalse();
      expect(step.hasFieldError('pathTarget')).toBeTrue();
    });

    it('falls back to an invalid control the user has touched', () => {
      step.substitutionFormlyFieldsSource = [{}];
      step.substitutionFormly = { get: () => ({ invalid: true, dirty: false, touched: false }) };
      expect(step.hasFieldError('pathSource')).toBeFalse();

      step.substitutionFormly = { get: () => ({ invalid: true, dirty: false, touched: true }) };
      expect(step.hasFieldError('pathSource')).toBeTrue();
    });
  });

  it('outbound mappings and read-only users cannot expand', () => {
    step.mapping = () => ({ direction: 'INBOUND' });
    step.stepperConfiguration = () => ({ readOnly: false });
    expect(step.expandArrayDisabled).toBeFalse();

    step.mapping = () => ({ direction: 'OUTBOUND' });
    expect(step.expandArrayDisabled).toBeTrue();

    step.mapping = () => ({ direction: 'INBOUND' });
    step.stepperConfiguration = () => ({ readOnly: true });
    expect(step.expandArrayDisabled).toBeTrue();
  });
});
