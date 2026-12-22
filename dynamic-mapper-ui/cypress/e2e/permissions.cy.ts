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
import { setupTestUser, cleanupTestUser } from './connector/connector.helpers';
import { DM_SERVICE } from '../support/dm-api';
import { buildInboundEventMapping } from '../support/dm-fixtures';
import { dismissDeprecationNotice, leaveApp, openInboundMappings } from '../support/dm-ui';

const CODE_TEMPLATE_ROUTE = 'c8y-pkg-dynamic-mapper/node3/codeTemplate/INBOUND_SMART_FUNCTION';
const EXTENSION_ROUTE = 'c8y-pkg-dynamic-mapper/node3/processorExtension';
const SERVICE_CONFIGURATION_ROUTE = 'c8y-pkg-dynamic-mapper/node3/serviceConfiguration';

type Persona = {
  /** Short label used in the user name and the test titles. */
  tag: string;
  /** The mapper role the persona holds; null = none (a read-only viewer). */
  role: string | null;
  user: IUser;
};

const makeUser = (tag: string, stamp: number): IUser =>
  ({
    userName: `cypress-perm-${tag}-${stamp}`,
    password: 'ZVfJbDXuN!3t',
    displayName: `Cypress Permission ${tag} ${stamp}`,
    email: `cypress-perm-${tag}-${stamp}@test.local`,
  }) as IUser;

/**
 * Who may do what. The service enforces it per endpoint (ROLE_DYNAMIC_MAPPER_ADMIN for connectors,
 * service configuration, code templates and extensions; ADMIN or CREATE for mappings), and the UI
 * mirrors it by disabling the controls. Reads are open on purpose, so a user with no mapper role
 * is a read-only viewer.
 *
 * Both layers are asserted: the API with each user's own credentials (the UI could be bypassed),
 * and the UI with each user logged in. Nothing is created on the tenant except the three users,
 * which are removed afterwards; the write requests are rejected, or sent to a name that does not
 * exist.
 */
describe('Permissions', () => {
  const stamp = Date.now();
  const personas: Record<'admin' | 'create' | 'viewer', Persona> = {
    admin: { tag: 'admin', role: 'ROLE_DYNAMIC_MAPPER_ADMIN', user: makeUser('admin', stamp) },
    create: { tag: 'create', role: 'ROLE_DYNAMIC_MAPPER_CREATE', user: makeUser('create', stamp) },
    viewer: { tag: 'viewer', role: null, user: makeUser('viewer', stamp) },
  };

  before(() => {
    Cypress.session.clearAllSavedSessions();
    Object.values(personas).forEach(({ user, role }) => setupTestUser(user, role));
  });

  after(() => {
    leaveApp();
    Object.values(personas).forEach(({ user }) => cleanupTestUser(user));
  });

  /** A request with the user's own credentials; the browser's cookies would take precedence over them. */
  const requestAs = (
    persona: Persona,
    method: 'GET' | 'POST' | 'PUT' | 'DELETE',
    path: string,
    body?: object,
  ): Cypress.Chainable<Cypress.Response<unknown>> => {
    cy.clearCookies();
    return cy.request({
      method,
      url: `${DM_SERVICE}${path}`,
      auth: { user: `${Cypress.env('C8Y_TENANT')}/${persona.user.userName}`, pass: persona.user.password as string },
      body,
      failOnStatusCode: false,
    });
  };

  const login = (persona: Persona) =>
    cy
      .getAuth(persona.user.userName, persona.user.password as string)
      .login()
      .disableGainsight();

  describe('API', () => {
    // The bodies are valid on purpose: Spring rejects an invalid body with 400 before the role guard
    // runs, which would hide a missing guard.
    const codeTemplate = {
      id: 'cypress-none',
      name: 'Cypress refused',
      description: 'Sent by the permissions spec; must never be stored',
      templateType: 'INBOUND_SMART_FUNCTION',
      direction: 'INBOUND',
      code: btoa('function onMessage(msg, context) { return []; }'),
      internal: false,
      readonly: false,
      defaultTemplate: false,
    };
    const mapping = buildInboundEventMapping(stamp);

    type Write = { label: string; method: 'POST' | 'PUT' | 'DELETE'; path: string; body?: object };
    const adminOnly: Write[] = [
      { label: 'create a code template', method: 'POST', path: '/configuration/code', body: codeTemplate },
      { label: 'change a code template', method: 'PUT', path: '/configuration/code/cypress-none', body: codeTemplate },
      { label: 'delete a code template', method: 'DELETE', path: '/configuration/code/cypress-none' },
      { label: 'delete an extension', method: 'DELETE', path: '/extension/cypress-none' },
    ];
    const mappingWrites: Write[] = [
      { label: 'create a mapping', method: 'POST', path: '/mapping', body: mapping },
      { label: 'validate a mapping', method: 'POST', path: '/mapping/validate', body: mapping },
      { label: 'test a mapping', method: 'POST', path: '/test/mapping', body: { mapping, payload: '{}', send: false } },
    ];

    (['viewer', 'create', 'admin'] as const).forEach((key) => {
      it(`${key}: can read the code templates, extensions, mappings and service configuration`, () => {
        const persona = personas[key];
        requestAs(persona, 'GET', '/configuration/code').its('status').should('eq', 200);
        requestAs(persona, 'GET', '/extension').its('status').should('eq', 200);
        requestAs(persona, 'GET', '/mapping?direction=INBOUND').its('status').should('eq', 200);
        requestAs(persona, 'GET', '/configuration/service').its('status').should('eq', 200);
      });
    });

    (['viewer', 'create'] as const).forEach((key) => {
      adminOnly.forEach(({ label, method, path, body }) => {
        it(`${key}: is refused to ${label}`, () => {
          requestAs(personas[key], method, path, body).its('status').should('eq', 403);
        });
      });

      it(`${key}: is refused to change the service configuration`, () => {
        // Send the configuration back as it is: harmless if a guard were ever missing.
        requestAs(personas[key], 'GET', '/configuration/service').then((current) => {
          requestAs(personas[key], 'PUT', '/configuration/service', current.body as object)
            .its('status')
            .should('eq', 403);
        });
      });
    });

    mappingWrites.forEach(({ label, method, path, body }) => {
      it(`viewer: is refused to ${label}`, () => {
        requestAs(personas.viewer, method, path, body).its('status').should('eq', 403);
      });
    });

    it('create: may validate a mapping', () => {
      requestAs(personas.create, 'POST', '/mapping/validate', mapping).its('status').should('eq', 200);
    });

    it('admin: passes the admin guards (an unknown name is 404, not 403)', () => {
      requestAs(personas.admin, 'DELETE', '/extension/cypress-none').its('status').should('eq', 404);
    });
  });

  describe('UI', () => {
    describe('viewer (no mapper role)', () => {
      beforeEach(() => login(personas.viewer));

      it('can open the code templates but cannot change them', () => {
        cy.visitShellAndWaitForSelector(CODE_TEMPLATE_ROUTE, 'en', '[data-cy="dm-code-template-select"]', 60000);
        cy.getByData('dm-code-template-rename').should('be.disabled');
        cy.getByData('dm-code-template-duplicate').should('be.disabled');
        cy.getByData('dm-code-template-save').should('be.disabled');
        cy.getByData('action-bar--button-more').filter(':visible').first().click();
        cy.getByData('dm-code-template-restore').filter(':visible').first().should('be.disabled');
        cy.getByData('dm-code-template-delete').filter(':visible').first().should('be.disabled');
      });

      it('can list the extensions but cannot add or reload them', () => {
        cy.visitShellAndWaitForSelector(EXTENSION_ROUTE, 'en', '[data-cy="dm-extension-add"]', 60000);
        cy.getByData('dm-extension-add').should('be.disabled');
        cy.getByData('dm-extension-reload').should('not.exist');
      });

      it('can read the service configuration but cannot import one', () => {
        cy.visitShellAndWaitForSelector(SERVICE_CONFIGURATION_ROUTE, 'en', '[data-cy="dm-service-config-expert-toggle"]', 60000);
        cy.getByData('action-bar--button-more').filter(':visible').first().click();
        cy.getByData('dm-service-config-import').filter(':visible').first().should('be.disabled');
        // Export is a read and stays available.
        cy.getByData('dm-service-config-export').filter(':visible').first().should('be.enabled');
      });

      it('can see the mappings but cannot add one', () => {
        openInboundMappings();
        cy.get('c8y-data-grid', { timeout: 60000 }).should('exist');
        dismissDeprecationNotice();
        cy.getByData('dm-mapping-add').filter(':visible').first().should('be.disabled');
      });
    });

    describe('create (mapping role only)', () => {
      beforeEach(() => login(personas.create));

      it('can add a mapping', () => {
        openInboundMappings();
        cy.get('c8y-data-grid', { timeout: 60000 }).should('exist');
        dismissDeprecationNotice();
        cy.getByData('dm-mapping-add').filter(':visible').first().should('be.enabled');
      });

      it('still cannot change code templates or extensions', () => {
        cy.visitShellAndWaitForSelector(CODE_TEMPLATE_ROUTE, 'en', '[data-cy="dm-code-template-select"]', 60000);
        cy.getByData('dm-code-template-rename').should('be.disabled');
        cy.getByData('dm-code-template-duplicate').should('be.disabled');

        cy.visitShellAndWaitForSelector(EXTENSION_ROUTE, 'en', '[data-cy="dm-extension-add"]', 60000);
        cy.getByData('dm-extension-add').should('be.disabled');
      });
    });

    describe('admin', () => {
      beforeEach(() => login(personas.admin));

      it('can use the admin controls', () => {
        cy.visitShellAndWaitForSelector(EXTENSION_ROUTE, 'en', '[data-cy="dm-extension-add"]', 60000);
        cy.getByData('dm-extension-add').should('be.enabled');
        cy.getByData('dm-extension-reload').should('be.visible');

        cy.visitShellAndWaitForSelector(CODE_TEMPLATE_ROUTE, 'en', '[data-cy="dm-code-template-select"]', 60000);
        cy.getByData('action-bar--button-more').filter(':visible').first().click();
        cy.getByData('dm-code-template-restore').filter(':visible').first().should('be.enabled');
      });
    });
  });
});
