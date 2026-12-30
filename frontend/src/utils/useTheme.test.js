import { renderHook, act } from '@testing-library/react';
import { describe, expect, it, beforeEach } from 'vitest';
import { useTheme } from './useTheme';

describe('useTheme', () => {
  beforeEach(() => {
    localStorage.clear();
    document.head.querySelectorAll('meta[name="theme-color"]').forEach(el => el.remove());
    document.documentElement.classList.remove('light');
    document.documentElement.removeAttribute('data-theme');
  });

  it('syncs meta theme-color tags when toggling between dark and light themes', () => {
    const lightMeta = document.createElement('meta');
    lightMeta.setAttribute('name', 'theme-color');
    lightMeta.setAttribute('media', '(prefers-color-scheme: light)');
    lightMeta.setAttribute('content', '#f8fafc');
    document.head.appendChild(lightMeta);

    const darkMeta = document.createElement('meta');
    darkMeta.setAttribute('name', 'theme-color');
    darkMeta.setAttribute('media', '(prefers-color-scheme: dark)');
    darkMeta.setAttribute('content', '#0b0f19');
    document.head.appendChild(darkMeta);

    localStorage.setItem('auditagent_theme', 'dark');
    const { result } = renderHook(() => useTheme());

    expect(document.documentElement).toHaveAttribute('data-theme', 'dark');
    expect(lightMeta).toHaveAttribute('content', '#0b0f19');
    expect(darkMeta).toHaveAttribute('content', '#0b0f19');

    act(() => {
      result.current.toggleTheme();
    });

    expect(document.documentElement).toHaveAttribute('data-theme', 'light');
    expect(document.documentElement).toHaveClass('light');
    expect(lightMeta).toHaveAttribute('content', '#f8fafc');
    expect(darkMeta).toHaveAttribute('content', '#f8fafc');
  });
});
