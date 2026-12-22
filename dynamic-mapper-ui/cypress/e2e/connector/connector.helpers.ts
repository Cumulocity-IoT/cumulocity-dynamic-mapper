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

import type { IUser } from '@c8y/client';
import { adminAuth } from '../../support/dm-api';
import { formField } from '../../support/dm-ui';

/**
 * Shared helpers for connector configuration tests
 */

export type MqttConnectionInput = {
  name: string;
  mqttHost: string;
  mqttPort: number;
  user: string;
  password: string;
  clientId: string;
};

const CONNECTOR_INSTANCE_URL =
  '/service/dynamic-mapper-service/configuration/connector/instance';

/**
 * Explicit basic-auth (technical/admin user from env) for cy.request calls.
 * cy.request does NOT carry the HttpOnly OAI-Secure session cookie, so admin API
 * calls (role assignment, connector cleanup) must authenticate explicitly —
 * otherwise they silently 401 and, with failOnStatusCode:false, leak resources.
 */

/**
 * Test user for connector tests - follows official Cumulocity pattern
 * @see https://community.cumulocity.com/t/cumulocity-app-and-plugin-testing-with-cypress-getting-started/7522
 */
export const createConnectorTestUser = (): IUser => {
  // Use a single unique suffix for userName, email AND displayName. Cumulocity
  // enforces uniqueness on the displayName/alias too (not just userName), so a
  // hardcoded displayName causes a 409 "users/Duplicate" on reruns whenever a
  // prior run's cleanup didn't complete.
  const suffix = Date.now();
  return {
    userName: `cypress-connector-${suffix}`,
    password: 'ZVfJbDXuN!3t',
    displayName: `Cypress Connector Test User ${suffix}`,
    email: `cypress-connector-${suffix}@test.local`,
  } as IUser;
};

/**
 * Setup test user before running connector tests
 * Uses technical user (from env vars) to create a test user with appropriate roles
 */
export const setupTestUser = (
  testUser: IUser,
  /** The mapper role to assign; `null` creates a user with no mapper role (a read-only viewer). */
  mapperRole: string | null = 'ROLE_DYNAMIC_MAPPER_ADMIN',
): void => {
  cy.getAuth().login();
  // The dynamic-mapper UI is its own standalone app (name "Dynamic Mapper",
  // contextPath c8y-pkg-dynamic-mapper). The test opens it directly, so the user
  // must have access to it — otherwise the app bounces to login in a redirect loop.
  cy.createUser(testUser, ['business'], ['administration', 'cockpit', 'Dynamic Mapper']);
  // createUser's `roles` argument assigns global role *groups* (via groupByName),
  // not individual ROLE_* permissions. The Dynamic Mapper plugin only activates
  // (registers its navigation + routes, and its REST calls succeed) for users
  // holding ROLE_DYNAMIC_MAPPER_ADMIN, so assign that microservice role directly.
  if (mapperRole) {
    assignRoleToUser(testUser.userName as string, mapperRole);
  }
};

/**
 * Assign an individual ROLE_* permission to a user (not a global role group).
 * Resolves the role's self reference, then POSTs a role reference to the user.
 */
const assignRoleToUser = (userName: string, roleId: string): void => {
  const tenant = Cypress.env('C8Y_TENANT');
  const auth = adminAuth();
  cy.request({ url: `/user/roles/${roleId}`, auth }).then((roleResp) => {
    cy.request({
      method: 'POST',
      url: `/user/${tenant}/users/${userName}/roles`,
      auth,
      body: { role: { self: roleResp.body.self } },
      // 409 if the role is already assigned — harmless on reruns
      failOnStatusCode: false,
    });
  });
};

/**
 * Cleanup test user after tests complete
 * Uses technical user (from env vars) to delete the test user
 */
export const cleanupTestUser = (testUser: IUser): void => {
  cy.getAuth().login().deleteUser(testUser);
};

/**
 * Navigate to connector configuration page
 * Assumes already authenticated as test user
 */
export const navigateToConnectorConfiguration = (): void => {
  // Navigate directly to the connector configuration route. The plugin's
  // navigator nodes carry no data-cy attributes and the menu labels are
  // "Configuration" → "Connectors" (not "Settings"/"Dynamic Mapper"/"Connector"),
  // so clicking through the nav is brittle. The route path mirrors the
  // NavigatorNode path in src/shared/misc/navigation.factory.ts
  // (`/c8y-pkg-dynamic-mapper/node3/connectorConfiguration`). Wait for the
  // Add-connector button via its data-cy hook (locale-proof, unlike its title).
  cy.visitShellAndWaitForSelector(
    'c8y-pkg-dynamic-mapper/node3/connectorConfiguration',
    'en',
    '[data-cy="dm-connector-add"]',
    60000
  );
};

/**
 * Get a connector's grid row name link by its identifier (data-cy hook added in
 * connector-link.renderer.component.ts). Stable across renames and locales.
 */
export const getConnector = (
  identifier: string
): Cypress.Chainable<JQuery<HTMLElement>> =>
  // Use a generous timeout: the grid reloads asynchronously after create/update,
  // and the status fetch can lag when connectors are actively (re)connecting.
  cy.get(`[data-cy="dm-connector-name-${identifier}"]`, { timeout: 15000 });

/** A broker property field of the connector form (Formly key `properties.<name>`). */
const connectorProperty = (name: string) => formField(`properties-${name}`);

/**
 * Fill MQTT connector form with provided values
 */
export const fillMqttConnectorForm = (
  mqttConnectionInput: MqttConnectionInput,
  connectorName: string
): void => {
  formField('connectorType').should('be.visible');
  // The type <option>s populate asynchronously from the connector specifications;
  // wait for them to load (beyond the placeholder) before selecting to avoid a race.
  formField('connectorType').find('option').should('have.length.greaterThan', 1);
  formField('connectorType').select('MQTT');
  formField('name').clear();
  formField('name').type(connectorName);
  connectorProperty('mqttHost').clear();
  connectorProperty('mqttHost').type(mqttConnectionInput.mqttHost);
  connectorProperty('mqttPort').clear();
  connectorProperty('mqttPort').type(String(mqttConnectionInput.mqttPort));
  connectorProperty('user').clear();
  connectorProperty('user').type(mqttConnectionInput.user);
  connectorProperty('password').clear();
  connectorProperty('password').type(mqttConnectionInput.password);
  connectorProperty('clientId').clear();
  connectorProperty('clientId').type(mqttConnectionInput.clientId);
};

/**
 * Add connector via UI and return created identifier
 */
export const addConnectorViaUi = (
  mqttConnectionInput: MqttConnectionInput,
  connectorName: string
): Cypress.Chainable<string> => {
  // Wait for the specifications BEFORE opening the drawer: it builds its connector-type
  // options once from the grid's already-loaded list, so opening it early shows "No items".
  cy.wait('@getConnectorSpecifications');
  cy.getByData('dm-connector-add').should('be.enabled').click();
  fillMqttConnectorForm(mqttConnectionInput, connectorName);
  // The drawer's save button stays disabled until the form is valid, so wait
  // for it to enable before clicking.
  cy.getByData('dm-connector-save').should('be.enabled').click();

  return cy.wait('@postConnector').then((interception) => {
    const identifier =
      interception.response?.body?.identifier ??
      interception.request.body?.identifier;

    expect(identifier, 'created connector identifier').to.be.a('string');
    expect(String(identifier), 'created connector identifier').to.not.equal('');

    return String(identifier);
  });
};

/**
 * Open a connector row's action (by connector identifier) and click an action by
 * its label (e.g. 'Edit', 'Delete', 'Duplicate'). The row is located via its
 * data-cy name hook; the action controls are defined in
 * src/shared/connector-configuration/action-controls.ts and are only offered for
 * disabled connectors held by an admin user.
 */
export const openConnectorRowAction = (
  identifier: string,
  actionLabel: string
): void => {
  // A drawer that was just saved is still leaving the DOM for a moment. Opening the next one while
  // it is there leaves two `dm-field-*` elements, and a command that picked both fails once the old
  // one is removed ("the page updated while this command was executing").
  cy.get('c8y-bottom-drawer').should('not.exist');
  getConnector(identifier).closest('[role="row"]').as('connectorRow');

  // c8y renders the Edit action as a dedicated primary button in the row
  // (data-cy="c8y-data-grid--edit-button-in-row"); the remaining actions
  // (Duplicate, Delete) live in the row's overflow "Actions" menu.
  if (actionLabel === 'Edit') {
    cy.get('@connectorRow')
      .find('[data-cy="c8y-data-grid--edit-button-in-row"]')
      .click({ force: true });
    return;
  }

  // Open the overflow menu. A forced click can land on a stale element when the grid
  // re-renders (connector status updates arrive in real time), so click normally (Cypress waits
  // for an attached, stable element) and retry if the menu did not open.
  const openMenu = (attempt: number): void => {
    cy.get('@connectorRow').find('[data-cy="c8y-data-grid--row-actions-dropdown"]').click();
    cy.get('body').then(($body) => {
      if ($body.find('.dropdown-menu:visible').length === 0 && attempt < 3) {
        openMenu(attempt + 1);
      }
    });
  };
  openMenu(1);
  cy.get('.dropdown-menu').filter(':visible').contains(actionLabel).click({
    force: true,
  });
};

/**
 * Toggle a connector's enabled state (by identifier) via the "Enabled" column
 * switch. This triggers a CONNECT/DISCONNECT operation (POST .../operation), NOT a
 * connector PUT — see ConnectorStatusEnabledRendererComponent.
 */
export const toggleConnectorEnabled = (identifier: string): void => {
  cy.getByData(`dm-connector-toggle-${identifier}`).click({ force: true });
};

/**
 * Delete a connector via the UI: open its row action menu, choose "Delete", and
 * confirm the modal.
 */
export const deleteConnectorViaUi = (identifier: string): void => {
  openConnectorRowAction(identifier, 'Delete');
  cy.get('[data-cy="c8y-confirm-modal--ok"]').click();
};

/**
 * Clean up a single connector via the API, authenticating with admin basic auth.
 *
 * We clear cookies first: after cy.login the browser holds an OAI-Secure session
 * cookie that cy.request auto-attaches. OAI-Secure enforces XSRF on state-changing
 * requests (DELETE), but cy.request doesn't send X-XSRF-TOKEN — so the cookie-auth'd
 * DELETE is rejected and (with failOnStatusCode:false) the connector silently leaks.
 * Stripping cookies forces clean basic-auth, which the proxy forwards to the tenant.
 */
export const deleteConnectorViaApi = (identifier: string): void => {
  cy.clearCookies();
  cy.request({
    method: 'DELETE',
    url: `${CONNECTOR_INSTANCE_URL}/${identifier}`,
    auth: adminAuth(),
    failOnStatusCode: false,
  });
};

/**
 * Guaranteed cleanup: delete EVERY connector whose name starts with "Cypress",
 * regardless of whether the current run tracked it. This returns the tenant to its
 * original state even if individual tests failed before their afterEach ran or
 * leaked an untracked connector. Safe to call in a global after() hook.
 */
export const deleteAllCypressConnectors = (): void => {
  cy.request({
    url: CONNECTOR_INSTANCE_URL,
    auth: adminAuth(),
    failOnStatusCode: false,
  }).then((resp) => {
    const body = resp.body as unknown;
    const items: Array<{ name?: string; identifier?: string }> = Array.isArray(
      body
    )
      ? body
      : (body as { connectors?: []; configurations?: [] })?.connectors ||
        (body as { configurations?: [] })?.configurations ||
        [];
    items
      .filter((c) => (c?.name || '').startsWith('Cypress') && c?.identifier)
      .forEach((c) => deleteConnectorViaApi(c.identifier as string));
  });
};
