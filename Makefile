.DEFAULT_GOAL := check

SHELL := /bin/bash -euo pipefail

RELEASE_IT := bunx --minimum-release-age 3d release-it

.PHONY: check-meta
check-meta:
	lefthook validate
	actionlint

.PHONY: lint
lint:
	bun fmt --check
	./gradlew detekt detektMain detektTest

.PHONY: lint-fix
lint-fix:
	bun fmt
	./gradlew detekt detektMain detektTest -PdetektAutoCorrect

.PHONY: check-config
check-config:
	docker compose --env-file /dev/null -f compose.yaml config --quiet --no-interpolate --no-env-resolution

.PHONY: check-migrations
check-migrations:
	squawk --no-error-on-unmatched-pattern 'src/main/resources/db/migration/*.sql' < /dev/null

.PHONY: check-vulns
check-vulns:
	trivy fs --scanners vuln --severity HIGH,CRITICAL --ignore-unfixed --exit-code 1 .

.PHONY: check-static
check-static: lint check-config check-migrations check-meta

.PHONY: check-static-fix
check-static-fix: lint-fix
	$(MAKE) check-static

.PHONY: check
check: check-config check-migrations check-meta check-vulns
	bun fmt --check
	./gradlew check

.PHONY: check-fix
check-fix: lint-fix
	$(MAKE) check

.PHONY: test
test:
	./gradlew test

.PHONY: build-image
build-image:
	./gradlew bootBuildImage \
		--imageName=hu553in/invites-keycloak:local

.PHONY: run-docker
run-docker:
	@if [ ! -e .env ] && [ ! -L .env ]; then \
	    (umask 077 && cp .env.example.docker .env); \
	fi
	docker compose up -d --wait

.PHONY: run-docker-rebuild
run-docker-rebuild: build-image
	$(MAKE) run-docker

.PHONY: stop-docker
stop-docker:
	docker compose down

.PHONY: run-local
run-local:
	@if [ ! -e .env ] && [ ! -L .env ]; then \
	    (umask 077 && cp .env.example.local .env); \
	fi
	docker compose up -d --wait db
	./gradlew bootRun

.PHONY: release-patch
release-patch:
	$(RELEASE_IT) patch

.PHONY: release-minor
release-minor:
	$(RELEASE_IT) minor

.PHONY: release-major
release-major:
	$(RELEASE_IT) major
