FROM node:22-trixie-slim@sha256:8aab0e10f343ab58893adc2250a47ec2bd1d3bf0d255e2d971a3045abbaea4e1 AS build
WORKDIR /build
COPY package.json package-lock.json ./
RUN npm ci --ignore-scripts
COPY . .
RUN npm run build

FROM nginx:1.30.9-alpine-slim@sha256:2192246648c6f5e77d39051cc572201eca0eb006a4bad0347eeab4768415b682
# The official image runs nginx as root; this lets uid 101 run it, as nginx-unprivileged did. 101
# cannot write /run, so the pid file moves to /tmp. The entrypoint's envsubst writes our config into
# conf.d, and nginx creates its temp directories in /var/cache/nginx at start, so 101 owns both. The
# stock default.conf is root-owned: the entrypoint could not replace it with ours and the container
# would exit.
RUN sed -i -e '/^user /d' -e 's,^pid .*,pid        /tmp/nginx.pid;,' /etc/nginx/nginx.conf \
    && rm /etc/nginx/conf.d/default.conf \
    && chown 101:0 /etc/nginx/conf.d /var/cache/nginx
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
