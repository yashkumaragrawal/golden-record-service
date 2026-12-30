#!/bin/sh
# Prints a fresh API_KEYS value. Keep it out of git.
k() { openssl rand -hex 16; }
echo "cobalt-springs:ADMIN:$(k),cobalt-springs:AGENT:$(k)"
