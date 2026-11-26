import js from '@eslint/js';
import tseslint from 'typescript-eslint';
import react from 'eslint-plugin-react';
import hooks from 'eslint-plugin-react-hooks';
import a11y from 'eslint-plugin-jsx-a11y';
import globals from 'globals';

const noFloatMoney = [
  { selector: "CallExpression[callee.name='parseFloat']", message: 'No float math on money (doc 11 section 10).' },
  { selector: "CallExpression[callee.name='Number']", message: 'No Number() on money (doc 11 section 10).' },
  { selector: "CallExpression[callee.property.name='toFixed']", message: 'No toFixed on money (doc 11 section 10).' },
];

export default tseslint.config(
  { ignores: ['dist', 'node_modules', 'coverage'] },
  { settings: { react: { version: '18.3' } } },
  js.configs.recommended,
  ...tseslint.configs.recommended,
  react.configs.flat.recommended,
  react.configs.flat['jsx-runtime'],
  a11y.flatConfigs.recommended,
  {
    files: ['**/*.{ts,tsx}'],
    languageOptions: { globals: { ...globals.browser } },
    plugins: { 'react-hooks': hooks },
    rules: {
      'react-hooks/rules-of-hooks': 'error',
      'react-hooks/exhaustive-deps': 'warn',
      'react/no-danger': 'error',
      'react/prop-types': 'off',
      '@typescript-eslint/no-unused-vars': ['error', { argsIgnorePattern: '^_', varsIgnorePattern: '^_' }],
    },
  },
  {
    files: ['**/*money*.{ts,tsx}', '**/*amount*.{ts,tsx}', 'src/features/{expenses,policies,review}/**/*.{ts,tsx}'],
    ignores: ['**/*.test.{ts,tsx}'],
    rules: { 'no-restricted-syntax': ['error', ...noFloatMoney] },
  },
  {
    // dependency rule (doc 11 section 2): shared and entities never import features/pages/app
    files: ['src/shared/**/*.{ts,tsx}', 'src/entities/**/*.{ts,tsx}'],
    ignores: ['**/*.test.{ts,tsx}'],
    rules: { 'no-restricted-imports': ['error', { patterns: ['@/features/*', '@/pages/*', '@/app/*'] }] },
  },
  { files: ['**/*.test.{ts,tsx}', 'src/test/**'], languageOptions: { globals: { ...globals.node, ...globals.vitest } } },
  { files: ['*.config.{js,ts}'], languageOptions: { globals: globals.node } },
);
