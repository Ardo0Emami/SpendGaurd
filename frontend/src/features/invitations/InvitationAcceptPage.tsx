import { useEffect, useState } from 'react';
import { useNavigate } from 'react-router-dom';
import { useForm } from 'react-hook-form';
import { zodResolver } from '@hookform/resolvers/zod';
import { z } from 'zod';
import { Alert, Button, Checkbox, FormControl, FormControlLabel, FormHelperText, FormLabel, Radio, RadioGroup, Stack, TextField, Typography } from '@mui/material';
import { PublicLayout } from '@/shared/ui/PublicLayout';
import { FormErrorSummary, applyFieldErrors } from '@/shared/ui/FormErrors';
import { LoadingState } from '@/shared/ui/states';
import { asApiError, messageFor } from '@/shared/api/problems';
import type { ApiError, MeResponse } from '@/shared/api/types';
import { passwordSchema } from '@/shared/lib/schemas';
import { tenantHome } from '@/shared/lib/permissions';
import { useGetMeQuery } from '@/features/auth';
import { useLoginMutation, useRedeemInvitationMutation } from '@/features/auth/api';

type Mode = 'NEW_ACCOUNT' | 'EXISTING_ACCOUNT';
export const INVALID_INVITATION = 'This invitation link is not valid. Ask your administrator for a new one.';

const newAccountSchema = z.object({ displayName: z.string().trim().min(1, 'Enter your name').max(200), password: passwordSchema });
const loginSchema = z.object({ email: z.string().trim().email('Enter a valid email address'), password: z.string().min(1, 'Enter your password') });

/**
 * Public landing page (Doc/11 section 7.7). The token lives in the URL fragment; it is read into memory once, removed from the
 * address bar immediately, sent only in the POST body, and never persisted. Sign-in for EXISTING_ACCOUNT happens inline so the
 * in-memory token survives (navigating away would lose it).
 */
export default function InvitationAcceptPage() {
  const nav = useNavigate();
  const [token] = useState(() => new URLSearchParams(location.hash.replace(/^#/, '')).get('token') ?? '');
  useEffect(() => {
    if (location.hash) history.replaceState(null, '', location.pathname + location.search);
  }, []);

  const [mode, setMode] = useState<Mode>('NEW_ACCOUNT');
  const { data: me, isLoading: meLoading } = useGetMeQuery();
  const [redeem, { isLoading }] = useRedeemInvitationMutation();
  const [error, setError] = useState<ApiError | null>(null);
  const [consent, setConsent] = useState(false);

  const done = (res: MeResponse) => {
    const known = new Set(me?.memberships.map((m) => m.membershipId) ?? []);
    const added = res.memberships.find((m) => !known.has(m.membershipId)) ?? res.memberships[0];
    nav(added ? tenantHome(added) : '/', { replace: true });
  };

  const nf = useForm<z.infer<typeof newAccountSchema>>({ resolver: zodResolver(newAccountSchema) });

  const submit = async (body: Parameters<typeof redeem>[0]) => {
    setError(null);
    try {
      done(await redeem(body).unwrap());
    } catch (e) {
      const err = asApiError(e);
      setError(err);
      // WEAK_PASSWORD is only returned after the token check passed, so it may be shown on the field
      if (err.code === 'VALIDATION_FAILED') applyFieldErrors(nf.setError, err, ['password', 'displayName']);
    }
  };
  const onNew = nf.handleSubmit((v) => submit({ mode: 'NEW_ACCOUNT', token, ...v }));

  if (!token) {
    return <PublicLayout title="Accept invitation"><Alert severity="error">{INVALID_INVITATION}</Alert></PublicLayout>;
  }

  // Any failure except validation and transport problems is the single generic message (no hint which condition applied).
  const generic = error && !['VALIDATION_FAILED', 'NETWORK_ERROR', 'REQUEST_TIMEOUT', 'LOGIN_RATE_LIMITED', 'RATE_LIMITED', 'SERVICE_UNAVAILABLE', 'INTERNAL_ERROR', 'CSRF_TOKEN_INVALID'].includes(error.code);

  return (
    <PublicLayout title="Accept invitation">
      {generic && <Alert severity="error" role="alert" sx={{ mb: 2 }}>{INVALID_INVITATION}</Alert>}
      {error && !generic && <FormErrorSummary error={error} />}
      <FormControl sx={{ mb: 2 }}>
        <FormLabel id="mode-label">How do you want to join?</FormLabel>
        <RadioGroup aria-labelledby="mode-label" value={mode} onChange={(e) => { setMode(e.target.value as Mode); setError(null); }}>
          <FormControlLabel value="NEW_ACCOUNT" control={<Radio />} label="Create a new account" />
          <FormControlLabel value="EXISTING_ACCOUNT" control={<Radio />} label="I already have an account" />
        </RadioGroup>
      </FormControl>

      {mode === 'NEW_ACCOUNT' && (
        <form onSubmit={onNew} noValidate aria-busy={isLoading}>
          <Stack spacing={2}>
            <TextField label="Your name" id="field-displayName" required autoComplete="name" {...nf.register('displayName')} error={!!nf.formState.errors.displayName} helperText={nf.formState.errors.displayName?.message} />
            <TextField
              label="Password"
              id="field-password"
              type="password"
              required
              autoComplete="new-password"
              {...nf.register('password')}
              error={!!nf.formState.errors.password}
              helperText={nf.formState.errors.password?.message ?? 'At least 12 characters.'}
            />
            <Button type="submit" variant="contained" disabled={isLoading}>Create account and join</Button>
          </Stack>
        </form>
      )}

      {mode === 'EXISTING_ACCOUNT' && (
        meLoading ? <LoadingState label="Checking your session" /> : !me ? (
          <InlineSignIn />
        ) : (
          <Stack spacing={2}>
            <Typography>
              Signed in as <strong>{me.user.email}</strong>. Add the invited workspace and its roles to this account.
            </Typography>
            <FormControl required error={false}>
              <FormControlLabel
                control={<Checkbox checked={consent} onChange={(e) => setConsent(e.target.checked)} />}
                label="I agree to join this workspace with this account"
              />
              <FormHelperText>Required. Your password is not used or changed.</FormHelperText>
            </FormControl>
            <Button
              variant="contained"
              disabled={!consent || isLoading}
              onClick={() => void submit({ mode: 'EXISTING_ACCOUNT', token, consent: true })}
            >
              Join workspace
            </Button>
          </Stack>
        )
      )}
    </PublicLayout>
  );
}

function InlineSignIn() {
  const [login, { isLoading }] = useLoginMutation();
  const [error, setError] = useState<ApiError | null>(null);
  const { register, handleSubmit, formState: { errors } } = useForm<z.infer<typeof loginSchema>>({ resolver: zodResolver(loginSchema) });
  return (
    <form onSubmit={handleSubmit(async (v) => { setError(null); try { await login(v).unwrap(); } catch (e) { setError(asApiError(e)); } })} noValidate>
      <Typography sx={{ mb: 1 }}>Sign in first as the account that has the invited email address.</Typography>
      {error && <Alert severity="error" role="alert" sx={{ mb: 1 }}>{messageFor(error)}</Alert>}
      <Stack spacing={2}>
        <TextField label="Email" type="email" autoComplete="username" required {...register('email')} error={!!errors.email} helperText={errors.email?.message} />
        <TextField label="Password" type="password" autoComplete="current-password" required {...register('password')} error={!!errors.password} helperText={errors.password?.message} />
        <Button type="submit" variant="outlined" disabled={isLoading}>Sign in</Button>
      </Stack>
    </form>
  );
}
