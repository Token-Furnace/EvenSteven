# Phone numbers outside US/Canada

`intl-numbers.tsv` is the one table of countries (tab separated). Numbers are made up or from
drama ranges; never call or text them. Source columns and emergency numbers are not yet all checked.

`known-*.txt` lists the cells that fail today, one file per module. A test fails on a new failing
cell and on a listed cell that now passes: the fix deletes its lines. `INTL_STRICT=1` fails on any.

    ./gradlew :screening-core:test :data:test :core-messaging:test :core-routing:test --tests '*IntlNumberMatrix*'
    ./gradlew :app:testDebugUnitTest --tests '*IntlNumberMatrixEmergencyTest'
