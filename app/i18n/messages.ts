import { russian } from './ru';
import { ukrainian } from './uk';

/** The English source text doubles as the key. Every catalog translates every message. */
export type Message = keyof typeof russian;
export type Catalog = Record<Message, string>;
type Values = Record<string, string | number>;
export type Translate = (message: Message, values?: Values) => string;

function format(message: string, values?: Values) {
  return values ? message.replace(/\{(\w+)\}/g, (placeholder, key: string) => String(values[key] ?? placeholder)) : message;
}
const translator = (catalog: Catalog): Translate => (message, values) => format(catalog[message], values);

export const english: Translate = format;
/** Created once, so the translation context keeps its identity across renders. */
export const translators = { en: english, ru: translator(russian), uk: translator(ukrainian) };
type Language = keyof typeof translators;
const supported = (code: string | null): code is Language => code !== null && Object.hasOwn(translators, code);

/** Follows the first language in the Android preferences that the app supports, else English. */
export function translatorFor(locales: readonly { languageCode: string | null }[]): Translate {
  const code = locales.map(({ languageCode }) => languageCode).find(supported);
  return code ? translators[code] : english;
}

export function isMessage(text: string): text is Message {
  return Object.hasOwn(russian, text);
}
