import js from '@eslint/js'
import globals from 'globals'
import reactHooks from 'eslint-plugin-react-hooks'
import reactRefresh from 'eslint-plugin-react-refresh'
import tseslint from 'typescript-eslint'
import { defineConfig, globalIgnores } from 'eslint/config'

export default defineConfig([
  globalIgnores(['dist']),
  {
    files: ['**/*.{ts,tsx}'],
    extends: [
      js.configs.recommended,
      tseslint.configs.recommended,
      reactHooks.configs.flat.recommended,
      reactRefresh.configs.vite,
    ],
    languageOptions: {
      globals: globals.browser,
    },
  },
  {
    // Deliberate colocation of helpers/constants beside a component (the same
    // pattern as shadcn variants and the auth hook): the registry forms export
    // their draft <-> request converters next to the form; QuirksEditor exports
    // its presets. Not hot-reload hazards — fast-refresh's single-export rule
    // is waived here. Tests are never hot-reloaded either.
    files: [
      'src/components/ui/**/*.tsx',
      'src/auth/AuthContext.tsx',
      'src/components/registry/QuirksEditor.tsx',
      'src/pages/connect/ModelForm.tsx',
      'src/pages/connect/ProviderForm.tsx',
      'src/test/**',
    ],
    rules: {
      'react-refresh/only-export-components': 'off',
    },
  },
])
