FROM node:22-trixie-slim@sha256:8aab0e10f343ab58893adc2250a47ec2bd1d3bf0d255e2d971a3045abbaea4e1 AS build
WORKDIR /build
COPY package.json package-lock.json ./
RUN npm ci --ignore-scripts
COPY . .
RUN npm run build && echo ar_test-client-key-not-a-secret000000000000000 > dist/k.txt

FROM nginxinc/nginx-unprivileged:1.30.6-alpine@sha256:f5116ed4606f3eb015dd4a8e28cb9b351476dc0ad4bc6e9f93b19cec130cdf03
COPY --from=build /build/dist/ /usr/share/nginx/html/
# The image's entrypoint substitutes only variables defined in the environment, so nginx's own
# `$http_host` and friends stay intact.
COPY nginx/default.conf.template /etc/nginx/templates/
# Runs before 20-envsubst-on-templates.sh, which writes the values into the nginx config.
COPY --chmod=0755 nginx/15-check-env.sh /docker-entrypoint.d/
ENV CONTROL_PLANE_UPSTREAM=http://control-plane:8080
EXPOSE 8080
USER 101
HEALTHCHECK CMD wget -q -O /dev/null http://127.0.0.1:8080/healthz || exit 1
