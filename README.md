# shadow-grove

[![Clojars Project](https://img.shields.io/clojars/v/com.thheller/shadow-grove.svg)](https://clojars.org/com.thheller/shadow-grove)

`shadow-grove` is a combination of pieces required to build performant DOM-driven user interfaces, scaling from small to very large. The goal is to have something written in ClojureScript with no extra dependencies and excellent performance out of the box.

Try it live in your browser via the [shadow-grove Playground](https://code.thheller.com/shadow-grove-playground/0.4.0/).

### Current Status

`shadow.grove` is far from finished but usable. Performance is [excellent](https://github.com/thheller/js-framework-shadow-grove). I have been using this for a few years now. Documentation is still in a terrible state though.

The [shadow-cljs UI](https://github.com/thheller/shadow-cljs/tree/master/src/main/shadow/cljs/ui) is sort of a reference application for all of this. You can experience it live at http://localhost:9630 if you have shadow-cljs running locally.

## Examples

The documentation is written as examples, one per concept, each a page you can read and try in the browser. See [examples/README.md](examples/README.md) for where to start and how to run them.

Larger projects:

- [shadow-cljs UI](https://github.com/thheller/shadow-cljs/tree/master/src/main/shadow/cljs/ui)
- [shadow-grove devtools](https://github.com/thheller/shadow-grove/blob/master/src/main/shadow/grove/devtools.cljs)
- [shadow-stack-mvp](https://github.com/thheller/shadow-stack-mvp) minimum viable project example ([compiled demo](https://code.thheller.com/demos/shadow-stack-mvp/))

## Headless UI Primitives & AI Agents

- **Headless UI SDK (`shadow.grove.ui`)**: Accessible primitives and composable behaviors ported from `@ui-sdk/core` — see [doc/ui-sdk.md](doc/ui-sdk.md).
- **Agent Skill & `AGENTS.md` Templates**: Copy-pasteable `AGENTS.md` instructions and the packaged [`shadow-grove` skill](.agents/skills/shadow-grove/SKILL.md) are documented in [doc/agents.md](doc/agents.md).
