import { useState } from 'react';
import { Navigate, useSearchParams } from 'react-router-dom';
import { useForm } from 'react-hook-form';
import { zodResolver } from '@hookform/resolvers/zod';
import { z } from 'zod';
import { Button, Stack, TextField } from '@mui/material';
import { PublicLayout } from '@/shared/ui/PublicLayout';
import { FormErrorSummary } from '@/shared/ui/FormErrors';
import { asApiError } from '@/shared/api/problems';
import { primeCsrf, readCsrfCookie } from '@/shared/api/baseApi';
import type { ApiError } from '@/shared/api/types';
import { homeFor, lastTenant, safeNext } from '@/shared/lib/permissions';
import { useGetMeQuery, useLoginMutation } from './api';

const schema = z.object({
  email: z.string().trim().min(1, 'Enter your email address').email('Enter a valid email address'),
  password: z.string().min(1, 'Enter your password'),
});
type Values = z.infer<typeof schema>;

export default function LoginPage() {
  const [params] = useSearchParams();
  const next = safeNext(params.get('next'));
  const { data: me } = useGetMeQuery();
  const [login, { isLoading }] = useLoginMutation();
  const [error, setError] = useState<ApiError | null>(null);
  const { register, handleSubmit, formState: { errors } } = useForm<Values>({ resolver: zodResolver(schema) });

  if (me) return <Navigate to={next ?? homeFor(me, lastTenant())} replace />;

  const onSubmit = async (v: Values) => {
    setError(null);
    if (!readCsrfCookie()) await primeCsrf();
    try {
      await login(v).unwrap(); // the redirect happens through the session query
    } catch (e) {
      setError(asApiError(e));
    }
  };

  return (
    <PublicLayout title="Sign in">
      <form onSubmit={handleSubmit(onSubmit)} noValidate aria-busy={isLoading}>
        <FormErrorSummary error={error} />
        <Stack spacing={2}>
          <TextField
            label="Email"
            type="email"
            autoComplete="username"
            required
            {...register('email')}
            error={!!errors.email}
            helperText={errors.email?.message}
            id="field-email"
          />
          <TextField
            label="Password"
            type="password"
            autoComplete="current-password"
            required
            {...register('password')}
            error={!!errors.password}
            helperText={errors.password?.message}
            id="field-password"
          />
          <Button type="submit" variant="contained" disabled={isLoading}>{isLoading ? 'Signing in…' : 'Sign in'}</Button>
        </Stack>
      </form>
    </PublicLayout>
  );
}
