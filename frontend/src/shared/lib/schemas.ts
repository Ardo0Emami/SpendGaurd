import { z } from 'zod';

/** Mirrors Doc/05 section 3.3 (min 12, max 128, no composition rules); the server stays authoritative. */
export const passwordSchema = z
  .string()
  .min(12, 'Use at least 12 characters')
  .max(128, 'Use at most 128 characters');
