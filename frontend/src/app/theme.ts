import { createTheme, type PaletteMode } from '@mui/material';

// Colours are never the only carrier of status (icon + text always accompany them). Tokens chosen for >= 4.5:1 text contrast.
export function makeTheme(mode: PaletteMode) {
  const dark = mode === 'dark';
  return createTheme({
    palette: {
      mode,
      primary: { main: dark ? '#90caf9' : '#0b57d0' },
      secondary: { main: dark ? '#d1b3ff' : '#6a3fb5' },
      error: { main: dark ? '#f2b8b5' : '#b3261e' },
      warning: { main: dark ? '#ffb74d' : '#8a4b00' },
      success: { main: dark ? '#81c784' : '#1b5e20' },
      info: { main: dark ? '#81d4fa' : '#01579b' },
      text: dark ? { secondary: '#c4c7c5' } : { secondary: '#444746' },
    },
    typography: { fontFamily: 'system-ui, -apple-system, "Segoe UI", Roboto, sans-serif' },
    components: {
      MuiButtonBase: { defaultProps: { disableRipple: false } },
      MuiCssBaseline: { styleOverrides: { ':focus-visible': { outline: '3px solid currentColor', outlineOffset: 2 } } },
    },
  });
}
