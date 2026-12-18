MODE ?= prod
.DEFAULT_GOAL := up

ifeq ($(MODE),prod)
COMPOSE_FILES := -f server/compose.prod.yaml
UP_FLAGS := -d --build --wait
else ifeq ($(MODE),dev)
COMPOSE_FILES := -f server/compose.dev.yaml
UP_FLAGS := --build --watch
else
$(error MODE must be prod or dev)
endif

export SLOPIFY_DOWNLOADER_UID := $(shell id -u | sed 's/^0$$/65532/')
COMPOSE := docker compose --env-file config/postgres.env $(COMPOSE_FILES)

.PHONY: up down token-keys rotate-token-key

token-keys:
	python3 server/token_keys.py $(MODE)

rotate-token-key:
	python3 server/token_keys.py $(MODE) --rotate

up: token-keys
	$(COMPOSE) up $(UP_FLAGS)

down:
	$(COMPOSE) down
