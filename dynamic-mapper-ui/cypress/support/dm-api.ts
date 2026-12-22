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
 * REST helpers for test setup/teardown against the dynamic-mapper-service.
 *
 * Use these instead of the UI for everything that is not the flow under test. All calls use
 * explicit admin basic auth and clear cookies first: after cy.login the OAI-Secure session
 * cookie is auto-attached and its XSRF protection rejects cookie-auth'd POST/DELETE that do
 * not carry X-XSRF-TOKEN.
 */
export const DM_SERVICE = '/service/dynamic-mapper-service';

export const adminAuth = (): { user: string; pass: string } => ({
  user: Cypress.env('C8Y_USERNAME'),
  pass: Cypress.env('C8Y_PASSWORD'),
});

/** Create a mapping (POST /mapping) and yield its id. */
export const createMappingViaApi = (payload: object): Cypress.Chainable<string> => {
  cy.clearCookies();
  return cy
    .request({ method: 'POST', url: `${DM_SERVICE}/mapping`, auth: adminAuth(), body: payload })
    .then((resp) => {
      expect(resp.status, 'create mapping status').to.be.oneOf([200, 201]);
      const id = String(resp.body.id);
      expect(id, 'created mapping id').to.match(/^\d+$/);
      return id;
    });
};

/**
 * Read a mapping (GET /mapping/<id>) with admin basic auth. Call it only while no UI session is
 * open (before login, or in teardown): cy.request attaches the browser's session cookie, and a
 * cookie plus basic auth conflict with a 401. Clearing cookies is not an option while the UI is
 * under test, because it logs the test user out. While the UI is open, assert on the UI's own
 * network calls with cy.intercept instead.
 */
export const getMappingViaApi = (id: string): Cypress.Chainable<Cypress.Response<any>> => {
  cy.clearCookies();
  return cy.request({ url: `${DM_SERVICE}/mapping/${id}`, auth: adminAuth() });
};

/** Read a mapping's unpublished draft (GET /mapping/<id>/draft); same cookie rule as above. */
export const getDraftViaApi = (id: string): Cypress.Chainable<Cypress.Response<any>> => {
  cy.clearCookies();
  return cy.request({ url: `${DM_SERVICE}/mapping/${id}/draft`, auth: adminAuth() });
};

/** Deactivate (an active mapping cannot be deleted) and delete a mapping; never fails. */
export const deleteMappingViaApi = (id: string): void => {
  cy.clearCookies();
  cy.request({
    method: 'POST',
    url: `${DM_SERVICE}/operation`,
    auth: adminAuth(),
    body: { operation: 'ACTIVATE_MAPPING', parameter: { id, active: 'false' } },
    failOnStatusCode: false,
  });
  cy.clearCookies();
  cy.request({
    method: 'DELETE',
    url: `${DM_SERVICE}/mapping/${id}`,
    auth: adminAuth(),
    failOnStatusCode: false,
  });
};

/** Delete every mapping with the given name (for mappings created through the UI). */
export const deleteMappingsByName = (name: string): void => {
  cy.clearCookies();
  cy.request({ url: `${DM_SERVICE}/mapping`, auth: adminAuth(), failOnStatusCode: false }).then(
    (resp) => {
      const all = Array.isArray(resp.body) ? resp.body : resp.body?.mappings || [];
      all
        .filter((m: { name?: string }) => m.name === name)
        .forEach((m: { id: string }) => deleteMappingViaApi(m.id));
    },
  );
};

/**
 * Guaranteed cleanup: delete every mapping whose name starts with "cypress" (case-insensitive),
 * tracked by the current run or not. Safe in a global after() hook.
 */
export const deleteAllCypressMappings = (): void => {
  cy.clearCookies();
  cy.request({ url: `${DM_SERVICE}/mapping`, auth: adminAuth(), failOnStatusCode: false }).then(
    (resp) => {
      const all = Array.isArray(resp.body) ? resp.body : resp.body?.mappings || [];
      all
        .filter((m: { name?: string }) => /^cypress/i.test(m.name || ''))
        .forEach((m: { id: string }) => deleteMappingViaApi(m.id));
    },
  );
};

/**
 * Guaranteed cleanup: delete every test user ("cypress-*") that a run failed to remove, for
 * example because its after() hook never ran.
 */
export const deleteAllCypressUsers = (): void => {
  const tenant = Cypress.env('C8Y_TENANT');
  cy.clearCookies();
  cy.request({
    url: `/user/${tenant}/users?pageSize=2000`,
    auth: adminAuth(),
    failOnStatusCode: false,
  }).then((resp) => {
    const users: Array<{ userName?: string }> = resp.body?.users || [];
    users
      .filter((u) => (u.userName || '').startsWith('cypress-'))
      .forEach((u) =>
        cy.request({
          method: 'DELETE',
          url: `/user/${tenant}/users/${encodeURIComponent(u.userName as string)}`,
          auth: adminAuth(),
          failOnStatusCode: false,
        }),
      );
  });
};

/**
 * Read the tenant-wide device-type subscription (GET /subscription/type). Yields the subscribed
 * types, or null when the endpoint is unavailable (for example outbound mapping disabled).
 * Same cookie rule as getMappingViaApi: call it only while no UI session is open.
 */
export const getTypeSubscriptionViaApi = (): Cypress.Chainable<string[] | null> => {
  cy.clearCookies();
  return cy
    .request({
      url: `${DM_SERVICE}/subscription/type`,
      auth: adminAuth(),
      failOnStatusCode: false,
    })
    .then((resp) => (resp.status === 200 ? ((resp.body?.types as string[]) ?? []) : null));
};

/** Replace the tenant-wide device-type subscription (PUT /subscription/type); never fails. */
export const setTypeSubscriptionViaApi = (types: string[]): void => {
  cy.clearCookies();
  cy.request({
    method: 'PUT',
    url: `${DM_SERVICE}/subscription/type`,
    auth: adminAuth(),
    body: { api: 'ALL', types },
    failOnStatusCode: false,
  });
};

/** Guaranteed cleanup: drop every "Cypress*" type from the type subscription, keep the rest. */
export const removeCypressTypeSubscriptions = (): void => {
  getTypeSubscriptionViaApi().then((types) => {
    if (types?.some((t) => t.startsWith('Cypress'))) {
      setTypeSubscriptionViaApi(types.filter((t) => !t.startsWith('Cypress')));
    }
  });
};

/**
 * Read the connector identifiers a mapping is deployed to (GET /deployment/defined/<identifier>,
 * yields a JSON array). The endpoint answers 415 without a JSON content-type, even for a GET.
 */
export const getDefinedDeploymentViaApi = (
  identifier: string,
): Cypress.Chainable<Cypress.Response<any>> => {
  cy.clearCookies();
  return cy.request({
    url: `${DM_SERVICE}/deployment/defined/${identifier}`,
    auth: adminAuth(),
    headers: { 'content-type': 'application/json' },
  });
};

/**
 * Create a custom code template (POST /configuration/code) and yield its id. The code is sent
 * Base64-encoded, as the service stores it.
 */
export const createCodeTemplateViaApi = (
  name: string,
  code: string,
  templateType: 'INBOUND_SMART_FUNCTION' | 'OUTBOUND_SMART_FUNCTION' = 'INBOUND_SMART_FUNCTION',
): Cypress.Chainable<string> => {
  cy.clearCookies();
  const id = `cypress${Date.now().toString(36)}${Math.random().toString(36).slice(2, 6)}`;
  return cy
    .request({
      method: 'POST',
      url: `${DM_SERVICE}/configuration/code`,
      auth: adminAuth(),
      body: {
        id,
        name,
        description: 'Created by a Cypress spec',
        templateType,
        direction: templateType === 'INBOUND_SMART_FUNCTION' ? 'INBOUND' : 'OUTBOUND',
        code: btoa(code),
        internal: false,
        readonly: false,
        defaultTemplate: false,
      },
    })
    .then((resp) => {
      expect(resp.status, 'create code template status').to.be.within(200, 299);
      return id;
    });
};

/** Read all code templates (GET /configuration/code), as a map by id. */
export const getCodeTemplatesViaApi = (): Cypress.Chainable<Record<string, { name?: string; code?: string }>> => {
  cy.clearCookies();
  return cy
    .request({ url: `${DM_SERVICE}/configuration/code`, auth: adminAuth() })
    .then((resp) => resp.body);
};

/** Delete one code template; a template that is already gone is fine. */
export const deleteCodeTemplateViaApi = (id: string): void => {
  cy.clearCookies();
  cy.request({
    method: 'DELETE',
    url: `${DM_SERVICE}/configuration/code/${id}`,
    auth: adminAuth(),
    failOnStatusCode: false,
  });
};

/**
 * Guaranteed cleanup: delete every custom code template whose name starts with "cypress"
 * (case-insensitive), including copies the UI made ("Cypress ... - Copy").
 */
export const deleteAllCypressCodeTemplates = (): void => {
  cy.clearCookies();
  cy.request({ url: `${DM_SERVICE}/configuration/code`, auth: adminAuth(), failOnStatusCode: false }).then(
    (resp) => {
      const all: Array<{ id: string; name?: string; internal?: boolean }> = Object.values(resp.body || {});
      all
        .filter((t) => !t.internal && /^cypress/i.test(t.name || ''))
        .forEach((t) => deleteCodeTemplateViaApi(t.id));
    },
  );
};

/** Name of the extension the fixture JAR registers (the file name without ".jar"). */
export const CYPRESS_EXTENSION_NAME = 'cypress-extension';

/**
 * Guaranteed cleanup: delete every external extension whose name starts with "cypress"
 * (DELETE /extension/<name>). Never touches other extensions.
 */
export const deleteAllCypressExtensions = (): void => {
  cy.clearCookies();
  cy.request({ url: `${DM_SERVICE}/extension`, auth: adminAuth(), failOnStatusCode: false }).then((resp) => {
    Object.keys(resp.body || {})
      .filter((name) => /^cypress/i.test(name))
      .forEach((name) =>
        cy.request({
          method: 'DELETE',
          url: `${DM_SERVICE}/extension/${encodeURIComponent(name)}?force=true`,
          auth: adminAuth(),
          failOnStatusCode: false,
        }),
      );
  });
};
