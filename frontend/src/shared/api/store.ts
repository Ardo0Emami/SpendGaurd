import { configureStore, createSlice, type PayloadAction } from '@reduxjs/toolkit';
import { useDispatch, useSelector, type TypedUseSelectorHook } from 'react-redux';
import { baseApi } from './baseApi';

// Only UI state lives here; all server state is RTK Query (doc 11 section 1).
const ui = createSlice({
  name: 'ui',
  initialState: { announcement: '', seq: 0 },
  reducers: {
    announce(state, a: PayloadAction<string>) {
      state.announcement = a.payload;
      state.seq += 1;
    },
  },
});
export const { announce } = ui.actions;

export function makeStore() {
  return configureStore({
    reducer: { [baseApi.reducerPath]: baseApi.reducer, ui: ui.reducer },
    middleware: (gdm) => gdm().concat(baseApi.middleware),
  });
}
export type AppStore = ReturnType<typeof makeStore>;
export type RootState = ReturnType<AppStore['getState']>;
export type AppDispatch = AppStore['dispatch'];
export const useAppDispatch: () => AppDispatch = useDispatch;
export const useAppSelector: TypedUseSelectorHook<RootState> = useSelector;
