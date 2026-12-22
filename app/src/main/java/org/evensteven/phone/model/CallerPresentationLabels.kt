package org.evensteven.phone.model

/**
 * #20 slice 2: the app-side labelRes extensions on CallerPresentation and the
 * screening CallerPresentation enum, and the int-keyed
 * callLogPresentationLabelRes function, moved de-resourced into their enum
 * homes (labelKey in :core-model / :screening-core, Presentation labelKey in
 * :data) and are resolved app-side by the model resolvers
 * (callerPresentationLabelRes / screeningCallerPresentationLabelRes /
 * callLogLabelRes). The caller-presentation vocabularies keep agreeing where
 * they overlap through those resolvers.
 */
