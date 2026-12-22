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

import type { IUser } from '@c8y/client';
import {
  createConnectorTestUser,
  setupTestUser,
  cleanupTestUser,
} from './connector/connector.helpers';
import {
  DM_SERVICE,
  createCodeTemplateViaApi,
  deleteAllCypressCodeTemplates,
} from '../support/dm-api';
import { leaveApp } from '../support/dm-ui';

const CODE_TEMPLATE_ROUTE = 'c8y-pkg-dynamic-mapper/node3/codeTemplate/INBOUND_SMART_FUNCTION';
const SMART_FUNCTION_CODE = `function onMessage(msg, context) {\n  return [];\n}\n`;
/** The factory template of the tab: always present, read-only, shipped with the service. */
const FACTORY_TEMPLATE = 'Default template for Smart Function';

/**
 * Journeys on the code template page (Configuration > Code templates > Inbound Smart Function):
 * browse a factory template (read-only), then rename, duplicate, edit, discard and delete a custom
 * one. The custom templates are created through the REST API, are named "Cypress ..." and are
 * swept after every spec. The shared code and the factory templates are never changed.
 *
 * State changes are asserted on the requests the UI sends (cy.intercept): the REST helpers clear
 * the browser's cookies, which would log the test user out of the open app.
 */
describe('Code templates', () => {
  const stamp = Date.now();
  let testUser: IUser;
  let templateName: string;

  before(() => {
    Cypress.session.clearAllSavedSessions();
    testUser = createConnectorTestUser();
    setupTestUser(testUser);
  });

  after(() => {
    leaveApp();
    deleteAllCypressCodeTemplates();
    cleanupTestUser(testUser);
  });

  /** A fresh custom template per test, so the tests do not depend on each other. */
  beforeEach(() => {
    templateName = `Cypress template ${stamp} ${Cypress._.random(1e6)}`;
    createCodeTemplateViaApi(templateName, SMART_FUNCTION_CODE);

    cy.getAuth(testUser.userName, testUser.password as string)
      .login()
      .disableGainsight();
    cy.intercept('GET', `${DM_SERVICE}/configuration/code`).as('getTemplates');
    cy.intercept('PUT', `${DM_SERVICE}/configuration/code/*`).as('putTemplate');
    cy.intercept('POST', `${DM_SERVICE}/configuration/code`).as('postTemplate');
    cy.intercept('DELETE', `${DM_SERVICE}/configuration/code/*`).as('deleteTemplate');

    cy.visitShellAndWaitForSelector(CODE_TEMPLATE_ROUTE, 'en', '[data-cy="dm-code-template-select"]', 60000);
    cy.wait('@getTemplates');
  });

  const selectTemplate = (name: string) => {
    cy.getByData('dm-code-template-select').select(name);
  };

  const openMoreMenu = () => {
    cy.getByData('action-bar--button-more').filter(':visible').first().click();
  };

  /** The rename / copy dialog: fill the name and confirm. */
  const submitTemplateDialog = (name: string) => {
    cy.get('.modal-dialog').within(() => {
      cy.get('input.form-control').first().clear();
      cy.get('input.form-control').first().type(name);
      cy.contains('button', 'Submit').click();
    });
  };

  it('shows a factory template read-only and keeps its edit actions disabled', () => {
    selectTemplate(FACTORY_TEMPLATE);

    cy.getByData('dm-code-template-readonly-chip').should('be.visible');
    cy.getByData('dm-code-template-rename').should('be.disabled');
    cy.getByData('dm-code-template-save').should('be.disabled');
    openMoreMenu();
    cy.getByData('dm-code-template-delete').filter(':visible').first().should('be.disabled');
    // Restoring the factory defaults stays available to an admin.
    cy.getByData('dm-code-template-restore').filter(':visible').first().should('be.enabled');
  });

  it('lists a custom template, which is editable and not read-only', () => {
    selectTemplate(templateName);

    cy.getByData('dm-code-template-readonly-chip').should('not.exist');
    cy.getByData('dm-code-template-rename').should('be.enabled');
    cy.getByData('dm-code-template-duplicate').should('be.enabled');
    // Nothing edited yet, so there is nothing to save.
    cy.getByData('dm-code-template-save').should('be.disabled');
    cy.getByData('dm-code-template-unsaved').should('not.exist');
  });

  it('saves an edit of the code', () => {
    selectTemplate(templateName);

    cy.get('c8y-editor .monaco-editor', { timeout: 20000 }).first().click();
    cy.get('c8y-editor textarea.inputarea').first().type('// cypress-edit ', { force: true });

    cy.getByData('dm-code-template-unsaved').should('be.visible');
    cy.getByData('dm-code-template-save').should('be.enabled').click();

    cy.wait('@putTemplate').then(({ request, response }) => {
      expect(response?.statusCode, 'status').to.be.within(200, 299);
      expect(request.body.name, 'name unchanged').to.eq(templateName);
      expect(atob(request.body.code), 'saved code').to.contain('// cypress-edit');
    });
    cy.getByData('dm-code-template-unsaved').should('not.exist');
  });

  it('discards an edit without saving it', () => {
    selectTemplate(templateName);

    cy.get('c8y-editor .monaco-editor', { timeout: 20000 }).first().click();
    cy.get('c8y-editor textarea.inputarea').first().type('// not wanted ', { force: true });
    cy.getByData('dm-code-template-unsaved').should('be.visible');

    cy.contains('button', 'Discard changes').click();

    cy.getByData('dm-code-template-unsaved').should('not.exist');
    cy.getByData('dm-code-template-save').should('be.disabled');
    cy.get('c8y-editor .view-lines').should('not.contain.text', 'not wanted');
  });

  it('renames a template', () => {
    const renamed = `${templateName} renamed`;
    selectTemplate(templateName);

    cy.getByData('dm-code-template-rename').click();
    submitTemplateDialog(renamed);

    cy.wait('@putTemplate').then(({ request, response }) => {
      expect(response?.statusCode, 'status').to.be.within(200, 299);
      expect(request.body.name, 'new name').to.eq(renamed);
    });
    cy.wait('@getTemplates');
    cy.getByData('dm-code-template-select').find('option').should('contain.text', renamed);
  });

  it('duplicates a template under a new name', () => {
    const copyName = `${templateName} copy`;
    selectTemplate(templateName);

    cy.getByData('dm-code-template-duplicate').click();
    submitTemplateDialog(copyName);

    cy.wait('@postTemplate').then(({ request, response }) => {
      expect(response?.statusCode, 'status').to.be.within(200, 299);
      expect(request.body.name, 'copy name').to.eq(copyName);
      expect(request.body.internal, 'copy is not internal').to.eq(false);
      expect(request.body.readonly, 'copy is not read-only').to.eq(false);
      expect(request.body.defaultTemplate, 'copy is no default').to.eq(false);
      // The editor puts a generated metadata header in front of the code; the function itself is kept.
      expect(atob(request.body.code), 'copy keeps the code').to.contain(SMART_FUNCTION_CODE);
    });
    cy.wait('@getTemplates');
    cy.getByData('dm-code-template-select').find('option').should('contain.text', copyName);
    cy.getByData('dm-code-template-select').find('option').should('contain.text', templateName);
  });

  it('deletes a custom template', () => {
    selectTemplate(templateName);

    openMoreMenu();
    cy.getByData('dm-code-template-delete').filter(':visible').first().should('be.enabled').click();

    cy.wait('@deleteTemplate').its('response.statusCode').should('be.within', 200, 299);
    cy.wait('@getTemplates');
    cy.getByData('dm-code-template-select').find('option').should('not.contain.text', templateName);
  });
});
