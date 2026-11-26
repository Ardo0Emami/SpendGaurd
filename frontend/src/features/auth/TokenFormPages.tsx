import { useEffect, useState } from 'react';
import { Link as RouterLink, useNavigate } from 'react-router-dom';
import { useForm } from 'react-hook-form';
import { zodResolver } from '@hookform/resolvers/zod';
import { z } from 'zod';
import { Alert, Button, Link, Stack, TextField } from '@mui/material';
import { PublicLayout } from '@/shared/ui/PublicLayout';
import { FormErrorSummary, applyFieldErrors } from '@/shared/ui/FormErrors';
import { asApiError } from '@/shared/api/problems';
import type { ApiError } from '@/shared/api/types';
import { passwordSchema } from '@/shared/lib/schemas';
import { useBootstrapMutation, useRedeemCredentialResetMutation } from './api';

/** Reads `#token=...` once into memory and removes it from the address bar (never persisted, never sent in a URL). */
function useFragmentToken(): string {
  const [token] = useState(() => new URLSearchParams(location.hash.replace(/^#/, '')).get('token') ?? '');
  useEffect(() => {
    if (location.hash) history.replaceState(null, '', location.pathname + location.search);
  }, []);
  return token;
}

const password = passwordSchema;

const bootstrapSchema = z.object({
  token: z.string().trim().min(1, 'Enter the setup token'),
  displayName: z.string().trim().min(1, 'Enter your name').max(200),
  password,
});

export function BootstrapPage() {
  const initial = useFragmentToken();
  const nav = useNavigate();
  const [bootstrap, { isLoading }] = useBootstrapMutation();
  const [error, setError] = useState<ApiError | null>(null);
  const { register, handleSubmit, setError: setFieldError, formState: { errors } } = useForm<z.infer<typeof bootstrapSchema>>({
    resolver: zodResolver(bootstrapSchema),
    defaultValues: { token: initial },
  });
  const onSubmit = async (v: z.infer<typeof bootstrapSchema>) => {
    setError(null);
    try {
      await bootstrap(v).unwrap();
      nav('/login', { replace: true, state: { bootstrapped: true } });
    } catch (e) {
      const err = asApiError(e);
      setError(err);
      applyFieldErrors(setFieldError, err, ['displayName', 'password']);
    }
  };
  return (
    <PublicLayout title="Create the first platform administrator">
      <form onSubmit={handleSubmit(onSubmit)} noValidate aria-busy={isLoading}>
        <FormErrorSummary error={error} />
        <Stack spacing={2}>
          <TextField label="Setup token" id="field-token" required autoComplete="off" {...register('token')} error={!!errors.token} helperText={errors.token?.message} />
          <TextField label="Your name" id="field-displayName" required autoComplete="name" {...register('displayName')} error={!!errors.displayName} helperText={errors.displayName?.message} />
          <TextField label="Password" id="field-password" type="password" required autoComplete="new-password" {...register('password')} error={!!errors.password} helperText={errors.password?.message} />
          <Button type="submit" variant="contained" disabled={isLoading}>Create administrator</Button>
        </Stack>
      </form>
    </PublicLayout>
  );
}

const resetSchema = z.object({ token: z.string().trim().min(1, 'Enter the one-time token'), newPassword: password });

export function CredentialResetPage() {
  const initial = useFragmentToken();
  const [redeem, { isLoading, isSuccess }] = useRedeemCredentialResetMutation();
  const [error, setError] = useState<ApiError | null>(null);
  const { register, handleSubmit, setError: setFieldError, formState: { errors } } = useForm<z.infer<typeof resetSchema>>({
    resolver: zodResolver(resetSchema),
    defaultValues: { token: initial },
  });
  const onSubmit = async (v: z.infer<typeof resetSchema>) => {
    setError(null);
    try {
      await redeem(v).unwrap();
    } catch (e) {
      const err = asApiError(e);
      setError(err);
      applyFieldErrors(setFieldError, err, ['newPassword']);
    }
  };
  return (
    <PublicLayout title="Set your password">
      {isSuccess ? (
        <Alert severity="success">
          Your password was set. <Link component={RouterLink} to="/login">Sign in</Link>
        </Alert>
      ) : (
        <form onSubmit={handleSubmit(onSubmit)} noValidate aria-busy={isLoading}>
          <FormErrorSummary error={error} />
          <Stack spacing={2}>
            <TextField label="One-time token" id="field-token" required autoComplete="off" {...register('token')} error={!!errors.token} helperText={errors.token?.message} />
            <TextField label="New password" id="field-newPassword" type="password" required autoComplete="new-password" {...register('newPassword')} error={!!errors.newPassword} helperText={errors.newPassword?.message} />
            <Button type="submit" variant="contained" disabled={isLoading}>Set password</Button>
          </Stack>
        </form>
      )}
    </PublicLayout>
  );
}
