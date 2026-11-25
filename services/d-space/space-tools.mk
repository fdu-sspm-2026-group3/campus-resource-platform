# Include from the repository Makefile to add the isolated management suite.
.PHONY: test-web-space test-space-management
test-web-space: ## Validate real Vue space management and HTTP intents
	node --test web/src/admin/seat/space-management.test.mjs

test-space-management: ## Validate D-space HTTP, concurrent PG writes and migrations
	$(MVN) -pl services/d-space -am -Dtest=SpaceManagementTest,SpaceManagementConcurrencyTest,SpaceProjectionMigrationTest,SpaceConsumerQueryTest,RoomTypeTest,RoomTypeMigrationTest,NonEmptyExceptionTest,ErrorVersionTest,SpaceSeedProtectionTest,SeatRetirementTest,SeatRetirementMigrationTest -Dsurefire.failIfNoSpecifiedTests=false -DargLine=-Djava.io.tmpdir=/private/tmp -Djunit.jupiter.tempdir.basedir=/private/tmp -B -ntp test
