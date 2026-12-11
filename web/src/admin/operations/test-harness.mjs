import { createRequire } from 'node:module'
import { resolve, dirname } from 'node:path'
import { pathToFileURL } from 'node:url'
import { readFileSync } from 'node:fs'
export const require = createRequire(resolve('web/package.json'))
export const { createSSRApp, createRenderer, nextTick } = require('vue')
export const { renderToString } = require('@vue/server-renderer')
export const { createServer } = await import(pathToFileURL(resolve(dirname(require.resolve('vite/package.json')), 'dist/node/index.js')).href)
export const json = (body, status = 200) => new Response(JSON.stringify(body), { status })
export const profile = permissions => ({ id: 2, username: 'fixture', displayName: '测试用户',
  departmentId: null, roles: ['SYSTEM_ADMIN'], permissions })
export function mount(Page, filename, configure = () => {}) {
  const savedDocument = globalThis.Document, savedShadow = globalThis.ShadowRoot
  globalThis.Document ??= class Document {}
  globalThis.ShadowRoot ??= class ShadowRoot {}
  const { parse, compileScript, compileTemplate } = require('@vue/compiler-sfc')
  function compile(component, sourceFile) {
  if (component.render) return
  if (!sourceFile) throw new Error('真实组件模板文件缺失')
  const { descriptor } = parse(readFileSync(sourceFile, 'utf8'))
  const script = compileScript(descriptor, { id: sourceFile })
  const compiled = compileTemplate({ source: descriptor.template.content, id: sourceFile, filename: sourceFile,
    compilerOptions: { bindingMetadata: script.bindings, hoistStatic: false } })
  if (compiled.errors.length) throw new Error(String(compiled.errors))
  const code = compiled.code.replace(/import \{([^}]+)\} from "vue"/g, (_, names) =>
    `const {${names.replaceAll(' as ', ': ')}} = Vue`).replace('export function render', 'function render')
  const javascript = require('typescript').transpileModule(code, { compilerOptions: { target: require('typescript').ScriptTarget.ES2022 } }).outputText
  component.render = new Function('Vue', javascript + '\nreturn render')(require('vue'))
  }
  compile(Page, filename)
  const element = type => ({ type, children: [], props: {}, text: '', parent: null, value: '',
    get options() { return this.children.filter(child => child.type === 'option') },
    selectedIndex: -1,
    ...(type === 'dialog' ? {
      showModal() { this.props.open = true },
      close() { this.props.open = false },
    } : {}),
    addEventListener() {}, removeEventListener() {}, setAttribute() {}, removeAttribute() {},
    getRootNode: () => ({ activeElement: null }), tagName: type.toUpperCase() })
  const renderer = createRenderer({
    createElement: element, createText: text => ({ ...element('#text'), text }),
    createComment: text => ({ ...element('#comment'), text }),
    setText: (node, text) => { node.text = text },
    setElementText: (node, text) => { node.text = text; node.children = [] },
    patchProp: (node, key, old, value) => { node.props[key] = value },
    insert(node, parent, anchor) {
      if (node.parent) node.parent.children.splice(node.parent.children.indexOf(node), 1)
      const index = anchor ? parent.children.indexOf(anchor) : -1
      parent.children.splice(index < 0 ? parent.children.length : index, 0, node); node.parent = parent
    },
    remove(node) { node.parent?.children.splice(node.parent.children.indexOf(node), 1) },
    parentNode: node => node.parent,
    nextSibling: node => node.parent?.children[node.parent.children.indexOf(node) + 1],
  })
  const root = element('root'), app = renderer.createApp(Page)
  // SSR加载的子组件也编译真实模板，不能只挂载父组件而漏掉实际表单。
  app.mixin({ beforeCreate() {
    if (!this.$options.render && this.$options.__file) compile(this.$options, this.$options.__file)
  } })
  app.provide(Symbol.for('v-scx'), { modules: new Set() })
  configure(app)
  app.mount(root)
  const nodes = node => [node, ...node.children.flatMap(nodes)]
  const unmount = app.unmount.bind(app)
  app.unmount = () => { unmount(); globalThis.Document = savedDocument; globalThis.ShadowRoot = savedShadow }
  return { app, find: (type, text) => nodes(root).find(node => node.type === type && (!text || node.text.includes(text))),
    all: type => nodes(root).filter(node => node.type === type),
    text: () => nodes(root).map(node => node.text).join(' '), root }
}
