import { expect, test } from 'bun:test';
import { readdirSync, readFileSync } from 'node:fs';
import { join } from 'node:path';
import { english, isMessage, translatorFor, translators } from '../../app/i18n/messages';
import { russian } from '../../app/i18n/ru';
import { ukrainian } from '../../app/i18n/uk';
import { connectionLabel, diagnostic } from '../../app/lib/remote';

const root = join(import.meta.dir, '../..');
const catalogs = { ru: russian, uk: ukrainian };

test('follows the first supported Android language and defaults to English', () => {
  const select = (...codes: string[]) => translatorFor(codes.map(languageCode => ({ languageCode })));
  expect(select('fr', 'ru', 'en')('Pick your TV')).toBe('Выберите телевизор');
  expect(select('en', 'ru')).toBe(english);
  expect(select('fr')).toBe(english);
  expect(select()).toBe(english);
  expect(translatorFor([{ languageCode: null }, { languageCode: 'ru' }])).toBe(translators.ru);
  expect(select('uk', 'ru')('Pick your TV')).toBe('Виберіть телевізор');
});

test('preserves all substitutions and leaves inserted device names intact', () => {
  const slots = (s: string) => (s.match(/\{\w+\}/g) ?? []).sort();
  for (const catalog of Object.values(catalogs)) {
    for (const [source, translation] of Object.entries(catalog)) {
      expect(translation.trim()).not.toBe('');
      expect(slots(translation)).toEqual(slots(source));
    }
  }
  expect(translators.ru('Open {name}', { name: '$1 {name}' })).toBe('Открыть «$1 {name}»');
});

test('translates connection details and preserves the original text of unknown TV errors', () => {
  const state = { waking: true, detail: 'Bluetooth is off' } as Parameters<typeof connectionLabel>[0];
  expect(connectionLabel(state, translators.ru)).toBe('Включение телевизора · Bluetooth выключен');
  expect(diagnostic('Handshake refused: HTTP 403', translators.ru)).toBe('Отказ при установке соединения: HTTP 403');
  expect(diagnostic('403 denied by TV', translators.ru)).toBe('403 denied by TV');
});

test('screens pass every user-visible English phrase through t()', () => {
  const files = ['App.tsx', ...readdirSync(join(root, 'app/components')).map((name) => `app/components/${name}`)];
  const found: string[] = [];
  for (const file of files) {
    readFileSync(join(root, file), 'utf8').split('\n').forEach((line, index) => {
      // JSX text such as <Text>Allow</Text>, and text props such as title="Stay connected".
      const jsxText = [...line.matchAll(/(?<![=-])>\s*([A-Z][A-Za-z ,.’'…-]*[a-z.…])\s*</g)].map((match) => match[1]);
      const props = [...line.matchAll(/\b(?:title|subtitle|description|label|placeholder|accessibilityLabel|accessibilityHint)="([A-Z][^"]*)"/g)].map((match) => match[1]);
      // Quoted sentences outside t(), e.g. condition ? 'Something happened' : …
      const sentences = [...line.matchAll(/(?<!\bt\()(['"])([A-Z][a-z]+(?: [^'"{}]+)+)\1/g)].map((match) => match[2]);
      for (const text of [...jsxText, ...props, ...sentences]) {
        if (text === undefined || text === 'OK' || text === 'LG TV' || isMessage(text)) continue;
        found.push(`${file}:${index + 1} ${text}`);
      }
    });
  }
  expect(found, 'Wrap these in t() from useTranslate() and add them to every catalog in app/i18n').toEqual([]);
});

test('every Android string resource is translated with the same placeholders', () => {
  const res = join(root, 'modules/wave-remote/android/src/main/res');
  const strings = (dir: string) => Object.fromEntries([...readFileSync(join(res, dir, 'strings.xml'), 'utf8')
    .matchAll(/<string name="(\w+)">([^<]*)<\/string>/g)].map(([, name, text]) => [name, ((text ?? '').match(/%\d\$[ds]/g) ?? []).join()]));
  const source = strings('values');
  for (const language of Object.keys(catalogs)) expect(strings(`values-${language}`)).toEqual(source);
});
