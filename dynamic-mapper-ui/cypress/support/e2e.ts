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

// ***********************************************************
// This example support/e2e.ts is processed and
// loaded automatically before your test files.
//
// This is a great place to put global configuration and
// behavior that modifies Cypress.
//
// You can change the location of this file or turn off
// automatically serving support files with the
// 'supportFile' configuration option.
//
// You can read more here:
// https://on.cypress.io/configuration
// ***********************************************************

import 'cumulocity-cypress/commands';
import { registerCommands } from './commands';
import { leaveApp } from './dm-ui';
import {
  deleteAllCypressCodeTemplates,
  deleteAllCypressExtensions,
  deleteAllCypressMappings,
  deleteAllCypressUsers,
  removeCypressTypeSubscriptions,
} from './dm-api';
import { deleteAllCypressConnectors } from '../e2e/connector/connector.helpers';
import packageJson from '../../package.json';

registerCommands();

// "ResizeObserver loop completed with undelivered notifications" is a harmless browser warning
// raised by resizable editors (the code/JSON editors); it must not fail a test. Any other
// uncaught application error still does.
Cypress.on('uncaught:exception', (err) => !err.message.includes('ResizeObserver loop'));

before(() => {
  Cypress.session.clearAllSavedSessions();
});

// Monaco 0.57 types through the browser's EditContext API when it exists (current Chrome). Cypress'
// synthetic key events never reach it, so the code editors could not be typed into. Hide the API
// from the app: Monaco then falls back to its hidden textarea, which Cypress can drive. (A browser
// launch flag cannot do this: current Chrome no longer lets the feature be switched off.)
Cypress.on('window:before:load', (win) => {
  Reflect.deleteProperty(win, 'EditContext');
});

// The app warns with a toast when the UI and the deployed microservice are on different versions
// (see DynamicMapperModule.warnOnVersionMismatch). Against a shared tenant the two routinely
// differ, and the toast covers the action bar and breaks clicks. Report the UI's own version as
// the backend version so every spec runs the same regardless of what is deployed.
beforeEach(() => {
  cy.intercept('GET', '**/service/dynamic-mapper-service/configuration/feature', (req) => {
    req.continue((res) => {
      if (res.body && typeof res.body === 'object') {
        res.body.backendVersion = packageJson.version;
      }
    });
  });
});

// Guaranteed cleanup: after every spec file, sweep all "Cypress*" connectors, "cypress*"
// mappings, "Cypress*" device types in the type subscription and "cypress-*" test users via the API (admin auth). `npm run e2e:cleanup` does the
// same standalone, for crashed runs. This returns the tenant to its original state even if a
// test failed before its afterEach ran, or leaked an untracked connector.
after(() => {
  leaveApp();
  deleteAllCypressMappings();
  deleteAllCypressCodeTemplates();
  deleteAllCypressExtensions();
  removeCypressTypeSubscriptions();
  deleteAllCypressConnectors();
  deleteAllCypressUsers();
});