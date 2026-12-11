# Contributing

Issues and pull requests are welcome. Bug reports, security reports, build problems and questions about how something works are all useful.

## AI help is welcome

Use whatever tools you like to find bugs, write patches or review code, AI included. You don't need to say so.

You are responsible for what you submit. Read it, test it, and be ready to explain it. A report should say what you ran and what you saw. A patch should build and pass the unit tests (`./gradlew testPublicReleaseUnitTest`).

## Before a pull request

- Keep it to one change. Small pull requests get reviewed faster.
- Native libraries are never committed by hand. They come from the recipe in `scripts/native/`, see [docs/NATIVE-LIBS.md](docs/NATIVE-LIBS.md).
- This app handles real funds. Anything that touches wallet or channel state needs a note on how it was tested.
