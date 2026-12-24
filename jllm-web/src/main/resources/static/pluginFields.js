/** The settings of a plugin as a form edits them: a value to and from the draft of its input. No Vue here. */

const UNITS = [['GB', 2 ** 30], ['MB', 2 ** 20], ['KB', 2 ** 10]];

function size(bytes) {
  const u = UNITS.find(([, n]) => bytes >= n && bytes % n === 0);
  return u ? bytes / u[1] + ' ' + u[0] : bytes + ' bytes';
}

/** What the input of a field holds for a value; undefined = nothing set. */
export function toDraft(field, value) {
  const none = value === undefined || value === null;
  switch (field.type) {
    case 'BOOL': return none ? false : value;
    case 'STRING_LIST': return none ? '' : value.join('\n');
    case 'STRING_MAP': return none ? {} : {...value};
    default: return none ? '' : String(value);
  }
}

/**
 * The value of a draft; null = empty, nothing to set. The server checks the value again, with all the rules.
 *
 * @throws Error with the message to show at the field
 */
export function fromDraft(field, draft) {
  const text = typeof draft === 'string' ? draft.trim() : draft;
  switch (field.type) {
    case 'INT':
      if (text === '') return null;
      if (!/^[+-]?\d+$/.test(text)) throw new Error('Must be a whole number');
      if (!Number.isSafeInteger(Number(text))) throw new Error('The number is too large');
      return Number(text);
    case 'NUMBER':
      if (text === '') return null;
      if (!Number.isFinite(Number(text))) throw new Error('Must be a number');
      return Number(text);
    case 'SIZE':
      if (text === '') return null;
      return /^\d+$/.test(text) && Number.isSafeInteger(Number(text)) ? Number(text) : text;
    case 'ENUM':
    case 'SECRET_REF':
      return text === '' ? null : text;
    case 'STRING_LIST': return draft.split('\n').map(l => l.trim()).filter(l => l);
    case 'STRING_MAP': return {...draft};
    default: return draft;   // STRING, BOOL
  }
}

export const same = (a, b) => JSON.stringify(a) === JSON.stringify(b);

/** A value as text, for a field that cannot be edited and for the default in the help. */
export function show(field, value) {
  if (value === undefined || value === null || value === '') return 'not set';
  if (field.type === 'BOOL') return value ? 'on' : 'off';
  if (field.type === 'STRING_LIST') return value.length ? value.join(', ') : 'empty';
  if (field.type === 'STRING_MAP') {
    return Object.entries(value).map(([k, v]) => k + ' = ' + v).join(', ') || 'empty';
  }
  return String(value);
}

/** The allowed range, e.g. "1 to 100"; empty when there is none. */
export function range(field) {
  const text = n => field.type === 'SIZE' ? size(n) : String(n);
  const min = field.min ?? null, max = field.max ?? null;
  if (min !== null && max !== null) return text(min) + ' to ' + text(max);
  if (min !== null) return 'at least ' + text(min);
  return max !== null ? 'at most ' + text(max) : '';
}

/**
 * Where the value in force comes from.
 *
 * @param level GLOBAL, ROLE or USER: the level the form edits
 */
export function origin(field, level) {
  if (field.locked && level === 'USER') return 'Set by the administrator';
  if (field.value !== undefined) return 'Set here';
  if (field.effective === undefined || field.effective === null) return 'Not set';
  switch (field.origin) {
    case 'file': return 'From the settings file';
    case 'global': return level === 'USER' ? 'Set by the administrator' : 'From Administration > Plugins';
    case 'role': return field.originRole ? 'From the role ' + field.originRole : 'From your role';
    case 'user': return 'Set by the user';
    default: return 'Default';
  }
}
