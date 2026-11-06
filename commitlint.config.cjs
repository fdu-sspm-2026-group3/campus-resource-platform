// ==============================================================================
//  commitlint 配置（docs/09-提交与版本管理规范.md §8）
//
//  只负责「格式」检查。语义与统计类检查（Implements 覆盖、行数、四段式拆分等）
//  由 scripts/check-commits.sh 负责。
//
//  本地钩子：见 .husky/commit-msg（已入库）。
//    ★ husky 9 起 `npx husky add` 已废弃，不要再按旧文档执行该命令；
//      新环境 `npm install` 后 husky 会生成 .husky/_ 包装脚本，
//      它读取同名的 .husky/commit-msg 并执行。
// ==============================================================================

module.exports = {
  extends: ['@commitlint/config-conventional'],
  rules: {
    // 自定义 type：contract（契约）、migration（迁移）是四段式提交的核心
    'type-enum': [
      2,
      'always',
      [
        'contract',
        'test',
        'feat',
        'fix',
        'refactor',
        'migration',
        'docs',
        'infra',
        'ci',
        'chore',
        'perf',
        'build',
        'revert',
      ],
    ],

    // scope 必须取自 docs/09 §3 的约定表，禁止跨服务 scope（如 m1-seat,d-space）
    'scope-enum': [
      2,
      'always',
      [
        'm1-seat',
        'd-space',
        'm2-room',
        'd-identity',
        'm3-ticket',
        'd-notify',
        'contracts',
        'web-student',
        'web-admin',
        'web-shared',
        'infra',
        'ci',
        'docs',
        'repo',
        'agent',
      ],
    ],
    'scope-empty': [2, 'never'],

    'subject-empty': [2, 'never'],
    'subject-max-length': [2, 'always', 72],
    'subject-full-stop': [2, 'never', '.'],
    'subject-case': [0], // 允许中文摘要

    // 强制写正文：讲清「做了什么、为什么」（任务书原文要求）
    'body-empty': [2, 'never'],
    'body-max-line-length': [0],

    'header-max-length': [2, 'always', 100],
    'footer-leading-blank': [1, 'always'],
  },
};
