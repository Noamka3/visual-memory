# The only place in which ffprobe and ffmpeg open a video that nobody has checked (docs/ARCHITECTURE.md,
# section 6.7). It holds no secrets and no code of this project except the two small scripts below.
#
# Build it with infra/scripts/build-decoder.sh, again once a month: the base is pinned, and the packages are
# the newest of Debian 13, so that security fixes arrive without a change of this file.
FROM debian:trixie-slim@sha256:faa19aad47c2bab02ff384beff2e98af8a452d6a089015a639b502e123d48979

RUN apt-get update -qq \
    && apt-get install -y -qq --no-install-recommends ffmpeg util-linux-extra \
    && rm -rf /var/lib/apt/lists/* \
    # Nothing here may run with other rights than those of its caller.
    && find / -xdev -perm /6000 -type f -exec chmod a-s {} + \
    # The program that ends the container. Nobody but root may read this copy, so the system does not let a
    # decoder that was taken over control it as a debugger (ptrace), and stop its clock.
    && install --mode=0111 /usr/bin/timeout /usr/local/bin/end-after \
    # What decides about the results of decoding. The ai-service keeps it with the evidence.
    && dpkg-query --show --showformat='${Version}' ffmpeg > /etc/decoder-version

COPY --chmod=0555 run-decoder check-isolation /usr/local/bin/

# How the ai-service and the scripts talk to each other. To be raised together with EXPECTED_INTERFACE in
# ai-service/app/decoding/container_sandbox.py.
LABEL dev.visual-memory.decoder.interface="1"

WORKDIR /out
USER 65534:65534
# The first argument is always the longest life of the container. It ends then, whatever happens outside.
ENTRYPOINT ["/usr/local/bin/end-after", "--signal=KILL"]
