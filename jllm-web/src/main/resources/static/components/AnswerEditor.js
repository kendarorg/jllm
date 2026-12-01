import {computed, ref, watch} from '../vendor/vue.esm-browser.prod.js';
import KeyValueTable from './KeyValueTable.js';

const TYPES = ['string', 'number', 'boolean', 'array', 'object'];

/** True for the answer shape {"jsonSchema": {...}}. */
export const isSchemaAnswer = a => !!a && typeof a === 'object' && !Array.isArray(a) && Object.keys(a).length === 1
  && !!a.jsonSchema && typeof a.jsonSchema === 'object';

const SAMPLE = {type: 'object', required: ['result'], properties: {result: {type: 'string'}}};

/**
 * The answer type of a task (flow task or catalogue task): free text, a JSON object with typed fields, or a JSON
 * Schema. A wrong answer is retried by the engine in every case. Edits `task.answer` in place. The schema is edited as
 * text and applied when it parses; the server checks it again (size, nesting, local $ref only) when the task is saved.
 */
export default {
  components: {KeyValueTable},
  props: {task: {type: Object, required: true}, readOnly: {type: Boolean, default: false}, idPrefix: {type: String, default: 'ae'}},
  setup(props) {
    const mode = computed(() => {
      const a = props.task.answer;
      return a === undefined || a === 'text' ? 'text' : isSchemaAnswer(a) ? 'schema' : 'fields';
    });
    const fields = computed(() => (mode.value === 'fields' ? props.task.answer : {}));
    const text = ref('');
    const error = ref('');
    const sync = () => { text.value = mode.value === 'schema' ? JSON.stringify(props.task.answer.jsonSchema, null, 2) : ''; error.value = ''; };
    watch(() => props.task, sync, {immediate: true});
    const setMode = m => {
      props.task.answer = m === 'text' ? 'text' : m === 'fields' ? {field: 'string'} : {jsonSchema: JSON.parse(JSON.stringify(SAMPLE))};
      sync();
    };
    const setFields = o => { props.task.answer = Object.keys(o).length ? o : {field: 'string'}; };
    const apply = v => {
      text.value = v;
      try {
        const s = JSON.parse(v);
        if (!s || typeof s !== 'object' || Array.isArray(s)) throw new Error('a schema is a JSON object');
        props.task.answer = {jsonSchema: s};
        error.value = '';
      } catch (e) { error.value = 'JSON: ' + e.message; }
    };
    return {mode, fields, text, error, setMode, setFields, apply, TYPES};
  },
  template: `
  <div>
    <div class="field"><label :for="idPrefix + '-shape'">Answer</label>
      <select :id="idPrefix + '-shape'" :value="mode" :disabled="readOnly" @change="setMode($event.target.value)">
        <option value="text">free text</option>
        <option value="fields">JSON object with fields</option>
        <option value="schema">JSON Schema</option></select></div>
    <div v-if="mode === 'fields'" class="field"><label>Fields (name → type; end the name with ? for optional)</label>
      <KeyValueTable :model-value="fields" key-label="Field" value-label="Type" :value-options="TYPES" new-key="field"
                     :read-only="readOnly" @update:model-value="setFields" /></div>
    <div v-if="mode === 'schema'" class="field"><label :for="idPrefix + '-schema'">JSON Schema</label>
      <textarea :id="idPrefix + '-schema'" rows="10" spellcheck="false" :value="text" :readonly="readOnly"
                @input="apply($event.target.value)"></textarea>
      <small class="muted">The answer must be JSON that fits the schema; if not, the step is retried. Say in the prompt what
        the answer must look like. Supported: type, enum, const, properties, required, additionalProperties, items, min/max
        limits, pattern, allOf/anyOf/oneOf/not and local $ref (#/$defs/...). Remote references are never fetched.</small>
      <p v-if="error" class="err" role="alert">{{ error }}</p></div>
  </div>
`,
};
