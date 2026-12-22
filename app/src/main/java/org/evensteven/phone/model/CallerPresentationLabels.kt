package org.evensteven.phone.model

/**
 * #20 slice 2: the app-side `CallerPresentation.labelRes` /
 * `ScreeningCallerPresentation.labelRes` extensions and the int-keyed
 * `callLogPresentationLabelRes` moved de-resourced into their enum homes
 * (`labelKey` in :core-model / :screening-core, `Presentation.labelKey` in
 * :data) and are resolved app-side by [org.evensteven.phone.model.LabelRes]
 * (`callerPresentationLabelRes` / `screeningCallerPresentationLabelRes` /
 * `callLogLabelRes`). The caller-presentation vocabularies keep agreeing
 * where they overlap through those resolvers.
 */
