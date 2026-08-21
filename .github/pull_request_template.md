## Summary

<!-- What user-visible or engineering problem does this solve? -->

## Scope and data-path impact

- [ ] USB reader unchanged
- [ ] RAW writer/recording queue unchanged
- [ ] EVT3 decoder unchanged
- [ ] Optional preview/algorithm work remains bounded and droppable
- [ ] Any item above that remains unchecked is explained with real-hardware integrity evidence

## Verification

- [ ] `testDebugUnitTest`
- [ ] `assembleDebug`
- [ ] Real device test, when hardware-facing
- [ ] No app-side block loss, write error, or new EVT3 source timeline gap

Test hardware, duration, settings, and results:

## Rights and privacy

- [ ] No secret, token, serial number, private recording, or machine-local path is included
- [ ] New dependency or asset has a documented source and redistribution license
- [ ] Documentation and compatibility statements are updated
