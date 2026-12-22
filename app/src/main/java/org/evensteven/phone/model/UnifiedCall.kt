package org.evensteven.phone.model

/**
 * #20 slice 2: the app-side `CallPhase.labelRes` / `AudioRoute.labelRes`
 * extensions moved de-resourced into :core-model (`CallEnums.kt` labelKey) and
 * are resolved app-side by [org.evensteven.phone.model.LabelResKt] resolvers
 * (`callPhaseLabelRes` / `audioRouteLabelRes`). This file stays as the model
 * package home the boundary tests pin; no declarations remain here.
 */
