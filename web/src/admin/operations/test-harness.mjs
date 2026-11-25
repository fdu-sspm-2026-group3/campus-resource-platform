import { createRequire } from 'node:module'
import { resolve, dirname } from 'node:path'
import { pathToFileURL } from 'node:url'
export const require = createRequire(resolve('web/package.json'))
export const { createSSRApp, createRenderer, nextTick } = require('vue')
export const { renderToString } = require('@vue/server-renderer')
export const { createServer } = await import(pathToFileURL(resolve(dirname(require.resolve('vite/package.json')), 'dist/node/index.js')).href)
export const json = (body, status = 200) => new Response(JSON.stringify(body), { status })
export const profile = permissions => ({ id: 2, username: 'fixture', displayName: '测试用户',
  departmentId: null, roles: ['SYSTEM_ADMIN'], permissions })
export function mount(Page) {
  const element = type => ({ type, children: [], props: {}, text: '', parent: null })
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
  app.mount(root)
  const nodes = node => [node, ...node.children.flatMap(nodes)]
  return { app, find: (type, text) => nodes(root).find(node => node.type === type && (!text || node.text.includes(text))),
    all: type => nodes(root).filter(node => node.type === type), root }
}
