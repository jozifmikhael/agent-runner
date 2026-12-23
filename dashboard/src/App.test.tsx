import { screen, within } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';
import { json, page, renderApp } from './test/support';

const fetchEmpty = () => vi.fn<typeof fetch>(async () => json(page([])));
const nav = () => screen.getByRole('navigation', { name: 'Main' });

describe('app shell', () => {
  it('navMarksTheCurrentPage', async () => {
    renderApp(fetchEmpty(), '/approvals');

    const current = within(nav())
      .getAllByRole('link')
      .filter((link) => link.getAttribute('aria-current') === 'page');
    expect(current.map((link) => link.getAttribute('href'))).toEqual([
      '/approvals',
    ]);
    expect(
      within(nav()).getByRole('link', { name: 'Runs' }).getAttribute('href'),
    ).toBe('/');
  });

  it('navListsOverviewFirst', () => {
    renderApp(fetchEmpty());

    const [first] = within(nav()).getAllByRole('link');
    expect(first!.textContent).toBe('Overview');
    expect(first!.getAttribute('href')).toBe('/overview');
  });

  it.each([
    '/',
    '/approvals',
    '/runs/00000000-0000-4000-8000-000000000001',
    '/nowhere',
  ])('streamIndicatorIsVisibleOnEveryRoute (%s)', async (route) => {
    renderApp(fetchEmpty(), route);

    expect(await screen.findByText(/^(live|reconnecting)$/)).toBeTruthy();
  });
});
