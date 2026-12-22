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
import { CYPRESS_EXTENSION_NAME, DM_SERVICE, deleteAllCypressExtensions } from '../support/dm-api';
import { leaveApp } from '../support/dm-ui';

const EXTENSION_ROUTE = 'c8y-pkg-dynamic-mapper/node3/processorExtension';
/** A JAR holding one extension entry; its name (the file name without ".jar") is what mappings refer to. */
const FIXTURE_JAR = 'cypress/fixtures/cypress-extension.jar';
/** Always present: the extensions that ship inside the service. */
const INTERNAL_EXTENSION = 'dynamic-mapper-extension-internal';

/**
 * Journeys on the processor extension page (Configuration > Processor extension):
 * the built-in extension is listed and cannot be deleted, a file that is not an extension is
 * rejected, and a valid extension JAR is uploaded, refused as a duplicate, replaced and deleted.
 *
 * The fixture JAR registers one extension named "cypress-extension" with a unique event name, so it
 * cannot clash with the extensions of the tenant. Other extensions are never touched; the sweep
 * after each spec deletes only extensions whose name starts with "cypress".
 */
describe('Processor extensions', () => {
  let testUser: IUser;

  before(() => {
    Cypress.session.clearAllSavedSessions();
    testUser = createConnectorTestUser();
    setupTestUser(testUser);
    // A crashed earlier run must not leave the fixture behind: the first upload would be a duplicate.
    deleteAllCypressExtensions();
  });

  after(() => {
    leaveApp();
    deleteAllCypressExtensions();
    cleanupTestUser(testUser);
  });

  beforeEach(() => {
    cy.getAuth(testUser.userName, testUser.password as string)
      .login()
      .disableGainsight();
    cy.intercept('GET', `${DM_SERVICE}/extension`).as('getExtensions');
    cy.intercept('POST', `${DM_SERVICE}/extension`).as('postExtension');
    cy.intercept('DELETE', `${DM_SERVICE}/extension/*`).as('deleteExtension');

    cy.visitShellAndWaitForSelector(EXTENSION_ROUTE, 'en', '[data-cy="dm-extension-add"]', 60000);
    cy.wait('@getExtensions');
  });

  const openAddDialog = () => {
    cy.getByData('dm-extension-add').should('be.enabled').click();
    cy.get('.modal-dialog c8y-drop-area').should('be.visible');
  };

  const dropFile = (file: string | { contents: unknown; fileName: string }) => {
    cy.get('.modal-dialog c8y-drop-area input[type="file"]').selectFile(file as never, { force: true });
  };

  const closeDialog = () => {
    cy.get('.modal-dialog').contains('button', /Done|Cancel/).click();
    cy.get('.modal-dialog').should('not.exist');
  };

  const cardOf = (name: string) => cy.getByData(`dm-extension-card-${name}`);

  it('lists the built-in extension as internal and does not allow deleting it', () => {
    cardOf(INTERNAL_EXTENSION).should('be.visible').and('contain.text', 'Internal');

    cardOf(INTERNAL_EXTENSION).find('button[title="Settings"]').click();
    cy.getByData(`dm-extension-delete-${INTERNAL_EXTENSION}`).should('be.disabled');
  });

  it('rejects a file that is not an extension and creates nothing', () => {
    openAddDialog();
    dropFile({ contents: Cypress.Buffer.from('this is not a jar'), fileName: 'cypress-invalid.jar' });

    cy.wait('@postExtension').its('response.statusCode').should('be.within', 400, 499);
    cy.get('.modal-dialog c8y-messages c8y-message').should('be.visible').and('not.be.empty');
    cy.getByData('dm-add-extension-name').should('not.exist');

    closeDialog();
    cardOf('cypress-invalid').should('not.exist');
  });

  it('uploads an extension, refuses a duplicate, replaces it on request and deletes it', () => {
    // Upload: the dialog confirms the name mappings will use, and the extension is listed as loaded.
    openAddDialog();
    dropFile(FIXTURE_JAR);
    cy.wait('@postExtension').its('response.statusCode').should('be.within', 200, 299);
    cy.getByData('dm-add-extension-name').should('contain.text', CYPRESS_EXTENSION_NAME);
    closeDialog();
    cy.wait('@getExtensions');
    cardOf(CYPRESS_EXTENSION_NAME).should('be.visible').and('contain.text', 'External').and('contain.text', 'Loaded');

    // The same file again is a conflict, unless replacing is switched on.
    openAddDialog();
    dropFile(FIXTURE_JAR);
    cy.wait('@postExtension').its('response.statusCode').should('eq', 409);
    cy.get('.modal-dialog c8y-messages c8y-message').should('be.visible').and('not.be.empty');
    cy.getByData('dm-add-extension-overwrite').find('input').check({ force: true });
    dropFile(FIXTURE_JAR);
    cy.wait('@postExtension').its('response.statusCode').should('be.within', 200, 299);
    cy.getByData('dm-add-extension-name').should('contain.text', CYPRESS_EXTENSION_NAME);
    closeDialog();
    cy.wait('@getExtensions');
    cardOf(CYPRESS_EXTENSION_NAME).should('have.length', 1);

    // Delete: confirm in the dialog; the card goes and the built-in extension stays.
    cardOf(CYPRESS_EXTENSION_NAME).find('button[title="Settings"]').click();
    cy.getByData(`dm-extension-delete-${CYPRESS_EXTENSION_NAME}`).should('be.enabled').click();
    cy.get('.modal-dialog').contains('button', 'Delete').click();
    cy.wait('@deleteExtension').its('response.statusCode').should('be.within', 200, 299);
    cardOf(CYPRESS_EXTENSION_NAME).should('not.exist');
    cardOf(INTERNAL_EXTENSION).should('be.visible');
  });
});
