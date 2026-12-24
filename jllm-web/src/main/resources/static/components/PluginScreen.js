import {onErrorCaptured, ref, shallowRef} from '../vendor/vue.esm-browser.prod.js';

/**
 * The component of a menu item of a plugin, loaded when the item is opened. What fails in it is told here and goes no
 * further: the rest of the application keeps working.
 */
export default {
  props: {item: {type: Object, required: true}, me: {type: Object, required: true}, param: {default: null}},
  setup(props) {
    const screen = shallowRef(null);
    const error = ref('');
    const fail = e => {
      console.error('The screen ' + props.item.key + ' failed', e);
      error.value = (e && e.message) || String(e);
    };
    onErrorCaptured(e => { fail(e); return false; });
    import('../' + props.item.url).then(m => {
      if (!m.default) throw new Error('it exports no component');
      screen.value = m.default;
    }).catch(fail);
    return {screen, error};
  },
  template: `
  <div v-if="error" class="banner banner-error" role="alert">The screen {{ item.label }} failed: {{ error }}</div>
  <component :is="screen" v-if="screen" :me="me" :param="param" />
`,
};
