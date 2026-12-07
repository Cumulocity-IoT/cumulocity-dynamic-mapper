// Karma configuration. It mirrors the one the Angular builder uses by default
// (node_modules/@angular/build/src/builders/karma/karma-config.js) and adds a coverage ratchet.
const path = require('path');

// Coverage floors. They sit just below the measured baseline and are only enforced on CI (CI=true), so a
// partial local run (for example `ng test --include=...`) does not fail. Raise them as coverage grows,
// never lower them. Measured 2026-12-07 after Phase 1 step 1, with every source file counted (see
// scripts/generate-coverage-all.js): statements 62.5%, branches 58.5%, functions 59.0%, lines 62.8%.
// Plan: docs/testing-coverage-plan.md.
const COVERAGE_FLOOR = { statements: 62, branches: 58, functions: 58, lines: 62 };

module.exports = function (config) {
  config.set({
    basePath: '',
    frameworks: ['jasmine'],
    plugins: [
      require('karma-jasmine'),
      require('karma-chrome-launcher'),
      require('karma-jasmine-html-reporter'),
      require('karma-coverage')
    ],
    jasmineHtmlReporter: {
      suppressAll: true // removes the duplicated traces
    },
    coverageReporter: {
      dir: path.join(__dirname, 'coverage', 'dynamic-mapper'),
      subdir: '.',
      reporters: [{ type: 'html' }, { type: 'text-summary' }],
      ...(process.env.CI ? { check: { global: COVERAGE_FLOOR } } : {})
    },
    reporters: ['progress', 'kjhtml'],
    browsers: ['Chrome'],
    customLaunchers: {
      ChromeHeadlessNoSandbox: {
        base: 'ChromeHeadless',
        flags: ['--no-sandbox', '--headless', '--disable-gpu', '--disable-dev-shm-usage']
      }
    },
    restartOnFileChange: true
  });
};
