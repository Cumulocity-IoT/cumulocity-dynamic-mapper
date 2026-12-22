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

/**
 * UI helpers shared by the specs. Keep selectors on `data-cy` hooks (`dm-<area>-<element>`).
 */

export const INBOUND_MAPPINGS_ROUTE = 'c8y-pkg-dynamic-mapper/node1/mappings/inbound';
export const OUTBOUND_MAPPINGS_ROUTE = 'c8y-pkg-dynamic-mapper/node1/mappings/outbound';

/**
 * The mappings page may show a one-off deprecation notice modal that covers the toolbar;
 * dismiss it via its data-cy hook if present.
 */
export const dismissDeprecationNotice = (): void => {
  cy.get('body').then(($body) => {
    if ($body.find('[data-cy="dm-deprecation-accept"]').length) {
      cy.getByData('dm-deprecation-accept').click();
    }
  });
};

/**
 * Open the inbound mappings page. Mirrors the NavigatorNode path in
 * src/shared/misc/navigation.factory.ts. The deprecation modal overlays (and hides) the shell,
 * so wait only for `body`; callers wait for the element they need after dismissing the modal.
 */
export const openInboundMappings = (): void => {
  cy.visitShellAndWaitForSelector(INBOUND_MAPPINGS_ROUTE, 'en', 'body', 60000);
};

/** Open the outbound mappings page (see openInboundMappings for the loading caveat). */
export const openOutboundMappings = (): void => {
  cy.visitShellAndWaitForSelector(OUTBOUND_MAPPINGS_ROUTE, 'en', 'body', 60000);
};

/**
 * A form field by its key (`data-cy="dm-field-<key>"`, stamped on every Formly field by the
 * dm-field-data-cy extension in shared.module.ts). Resolves to the editable control itself, in
 * case a custom field type puts the hook on its host element instead of the inner input.
 */
export const formField = (key: string): Cypress.Chainable<JQuery<HTMLElement>> =>
  cy.getByData(`dm-field-${key}`).then(($el) =>
    $el.is('input,textarea,select') ? cy.wrap($el) : cy.wrap($el).find('input,textarea,select')
  );

/** Pick an option in a c8y-select identified by its data-cy hook. */
export const selectC8yOption = (hook: string, optionText: string): void => {
  cy.getByData(hook).click();
  cy.get('.dropdown-menu').filter(':visible').contains(optionText).click();
};

/** The c8y-stepper-buttons host carries the data-cy; click the labelled button inside. */
export const stepperButton = (hook: string, label: string): Cypress.Chainable =>
  cy.getByData(hook).find('button').contains(label).click();

/**
 * The c8y action bar collapses overflowing buttons into a "more" menu, so a hook can match
 * both an inline and a hidden copy: target the visible one.
 */
export const toolbarButton = (hook: string): Cypress.Chainable<JQuery<HTMLElement>> =>
  cy.getByData(hook).filter(':visible').first();

/**
 * Navigate away from the app before teardown code that clears cookies (REST cleanup does).
 * Otherwise the still-open app loses its session, redirects to a login page and the next
 * command can hang on a page load that never completes.
 */
export const leaveApp = (): void => {
  // cy.visit('about:blank') is not supported (resolved against baseUrl -> 404), so serve a
  // stub page from the dev server's origin and visit that.
  cy.intercept('GET', '/cypress-blank', {
    headers: { 'content-type': 'text/html' },
    body: '<!doctype html><title>blank</title>',
  });
  cy.visit('/cypress-blank');
};

/**
 * Drive the Add-mapping flow for an inbound SMART_FUNCTION mapping up to (and including) the
 * test step of the stepper: type drawer (expert mode, Smart Function), connector, general
 * settings (name + topic), default templates and default code. Leaves the stepper on the test
 * step; the caller decides whether to dry-run, confirm or cancel.
 *
 * A SMART_FUNCTION is used on purpose: it needs no device-identifier substitution, so the
 * validity gate passes without clicking template-tree nodes. For OUTBOUND the topic is the publish
 * topic (the mapping topic fields are hidden in that direction). Hooks: dm-mapping-*, plus the Formly
 * ids #mappingName / #mappingTopic / #mappingTopicSample (stable, defined in the form).
 */
export const driveSmartFunctionStepperToTestStep = (
  name: string,
  topic: string,
  direction: 'INBOUND' | 'OUTBOUND' = 'INBOUND',
  /** OUTBOUND only: runs while the Subscription step is showing; the default leaves it on Skip. */
  onSubscriptionStep?: () => void
): void => {
  // 1. Open the Add-mapping type drawer.
  cy.getByData('dm-mapping-add').filter(':visible').first().click();

  // 2. Type drawer: expert mode -> Smart Function transformation -> Continue. Wait for the
  //    code-template select to load + auto-select a template, otherwise the new mapping has no
  //    code and the stepper won't open.
  cy.getByData('dm-mapping-type-expert-mode-toggle').click({ force: true });
  selectC8yOption('dm-mapping-type-transformation-type-select', 'Smart Function');
  cy.getByData('dm-mapping-type-code-template-select').should('be.visible');
  cy.getByData('dm-mapping-type-continue').should('be.enabled').click();

  // 3. Connector step: selecting a row enables Next (the header select-all has no hook).
  cy.getByData('dm-mapping-stepper-buttons-connector').should('be.visible');
  cy.get('d11r-mapping-connector [data-cy="c8y-data-grid--checkbox"]')
    .first()
    .click({ force: true });
  cy.getByData('dm-mapping-stepper-buttons-connector')
    .find('button')
    .contains('Next')
    .should('not.be.disabled');
  stepperButton('dm-mapping-stepper-buttons-connector', 'Next');

  // 4. General settings: name + topic. The sample must have the same number of topic levels
  //    as the mapping topic; ours has no wildcards, so the sample is identical.
  formField('name').clear();
  formField('name').type(name);
  const topicKey = direction === 'OUTBOUND' ? 'publishTopic' : 'mappingTopic';
  formField(topicKey).clear();
  formField(topicKey).type(topic);
  formField(`${topicKey}Sample`).clear();
  formField(`${topicKey}Sample`).type(topic);
  if (direction === 'OUTBOUND') {
    // The execution filter is required for outbound mappings and starts empty.
    formField('executionFilterMode').select('Filter by type');
    formField('executionFilterValue').clear();
    formField('executionFilterValue').type('c8y_TestEvent');
  }
  cy.getByData('dm-mapping-stepper-buttons-general')
    .find('button')
    .contains('Next')
    .should('not.be.disabled');
  stepperButton('dm-mapping-stepper-buttons-general', 'Next');

  // Outbound mappings have a Subscription step between general settings and templates.
  if (direction === 'OUTBOUND') {
    cy.getByData('dm-mapping-stepper-buttons-subscription').should('be.visible');
    onSubscriptionStep?.();
    stepperButton('dm-mapping-stepper-buttons-subscription', 'Next');
  }

  // 5. Templates and 6. transformation code: accept the defaults.
  stepperButton('dm-mapping-stepper-buttons-templates', 'Next');
  stepperButton('dm-mapping-stepper-buttons-transformation', 'Next');

  // 7. The test step is now showing.
  cy.getByData('dm-mapping-stepper-buttons-test').should('be.visible');
};

/**
 * Open a tab of the mapping editor (edit route) by its label. The dm-unified-editor-tab-* hooks
 * sit on c8y's hidden tab registration elements (zero height); the clickable headers are rendered
 * by the tabs outlet, so click those by label (the locale is forced to "en"). The active tab has
 * pointer-events: none, and which tab the editor opens on depends on the mapping type, so a tab
 * that is already open is left alone.
 */
export const openEditorTab = (label: 'Connector' | 'General Settings' | 'Subscription' | 'Templates' | 'Transformation' | 'Testing'): void => {
  cy.get('c8y-tabs-outlet')
    .contains('a', label)
    .then(($tab) => {
      if (getComputedStyle($tab[0]).pointerEvents !== 'none') {
        cy.wrap($tab).click();
      }
    });
};

/**
 * The expression of a JSONata field (`d11r-jsonata-input`, a Monaco editor). Monaco renders spaces as
 * non-breaking spaces and has no input value, so the text is read from the rendered lines.
 */
export const jsonataFieldText = (key: string): Cypress.Chainable<string> =>
  cy
    .getByData(`dm-field-${key}`)
    .find('.view-lines')
    .invoke('text')
    .then((text) => text.replace(/\u00a0/g, ' '));

/**
 * Monaco's keyboard target: a hidden `textarea.inputarea`, or the `.native-edit-context` element in
 * browsers that support the EditContext API (current Chrome), where there is no textarea.
 */
const MONACO_INPUT = 'textarea.inputarea, .native-edit-context';

/** Replaces the expression of a JSONata field. Types through Monaco's keyboard target. */
export const typeJsonataField = (key: string, expression: string): void => {
  cy.getByData(`dm-field-${key}`).find('.monaco-editor').click();
  cy.getByData(`dm-field-${key}`).find(MONACO_INPUT).first().type('{selectall}{backspace}', { force: true });
  cy.getByData(`dm-field-${key}`)
    .find(MONACO_INPUT)
    .first()
    .type(expression, { force: true, parseSpecialCharSequences: false });
};
