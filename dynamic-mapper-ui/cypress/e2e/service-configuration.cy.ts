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
import { DM_SERVICE } from '../support/dm-api';
import { leaveApp } from '../support/dm-ui';

const SERVICE_CONFIGURATION_ROUTE = 'c8y-pkg-dynamic-mapper/node3/serviceConfiguration';
const EXPERT_MODE_STORAGE_KEY_PATTERN = /expert/i;

/**
 * Journeys on the service configuration page (Configuration > Service configuration):
 * - the page renders the stored configuration and the expert toggle reveals the advanced settings;
 * - the export downloads the same document the service holds.
 *
 * Read-only on purpose: the configuration is a single tenant-wide document, so no spec here
 * changes it. Import is covered by the unit tests, where a failed run cannot leave the tenant
 * with a wrong configuration.
 */
describe('Service configuration', () => {
  let testUser: IUser;

  before(() => {
    Cypress.session.clearAllSavedSessions();
    testUser = createConnectorTestUser();
    setupTestUser(testUser);
  });

  after(() => {
    leaveApp();
    cleanupTestUser(testUser);
  });

  beforeEach(() => {
    cy.getAuth(testUser.userName, testUser.password as string)
      .login()
      .disableGainsight();
    cy.intercept('GET', `${DM_SERVICE}/configuration/service`).as('getServiceConfiguration');

    // Expert mode is remembered in localStorage; start every journey from the default.
    cy.visitShellAndWaitForSelector(SERVICE_CONFIGURATION_ROUTE, 'en', 'body', 60000);
    cy.window().then((win) => {
      Object.keys(win.localStorage)
        .filter((key) => EXPERT_MODE_STORAGE_KEY_PATTERN.test(key))
        .forEach((key) => win.localStorage.removeItem(key));
    });
    cy.reload();
    cy.wait('@getServiceConfiguration', { timeout: 60000 });
  });

  it('shows the expert-only settings only after switching expert mode on', () => {
    cy.getByData('dm-service-config-expert-toggle').filter(':visible').first().as('toggle');

    cy.contains('Outbound mappings').should('not.exist');

    cy.get('@toggle').click();
    cy.contains('Outbound mappings').should('be.visible');
    cy.get('@toggle').should('contain', 'on');

    cy.get('@toggle').click();
    cy.contains('Outbound mappings').should('not.exist');
  });

  it('exports the configuration the service holds', () => {
    // The page loaded the stored configuration in beforeEach; the export must carry the same keys.
    cy.get<{ response: { statusCode: number; body: Record<string, unknown> } }>(
      '@getServiceConfiguration.all'
    ).then((calls) => {
      const stored = calls[calls.length - 1].response;
      expect(stored.statusCode).to.eq(200);
      const keys = Object.keys(stored.body);
      expect(keys, 'stored configuration keys').to.not.be.empty;

      cy.getByData('action-bar--button-more').filter(':visible').first().click();
      cy.getByData('dm-service-config-export').filter(':visible').first().click();

      cy.readFile(`${Cypress.config('downloadsFolder')}/service-configuration.json`, {
        timeout: 30000,
      }).then((exported: Record<string, unknown>) => {
        expect(exported, 'exported document').to.be.an('object');
        keys.forEach((key) => {
          expect(exported, `exported key "${key}"`).to.have.property(key);
        });
      });
    });
  });
});
