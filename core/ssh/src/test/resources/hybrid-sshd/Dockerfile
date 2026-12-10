# Server for SshHybridHostKeyRigTest: OpenSSH 10.6 or newer, which has the
# ssh-mldsa44-ed25519 host key type. Alpine edge is the first release line that
# ships such an OpenSSH. The server has this one host key, offers no other
# host key type, and accepts password or key authentication; the CI rig
# authenticates with the hybrid user key at /rig-user-key.
FROM alpine:edge
RUN apk add --no-cache openssh-server && \
    mkdir -p /run/sshd /etc/ssh/sshd_config.d /root/.ssh && \
    echo 'root:rigpassword' | chpasswd && \
    ssh-keygen -t mldsa44-ed25519 -f /etc/ssh/ssh_host_mldsa44_ed25519_key -N '' -C hybrid-rig && \
    ssh-keygen -t mldsa44-ed25519 -f /rig-user-key -N '' -C rig-user && \
    cp /rig-user-key.pub /root/.ssh/authorized_keys && \
    chmod 700 /root/.ssh && \
    chmod 600 /root/.ssh/authorized_keys /rig-user-key && \
    printf 'HostKey /etc/ssh/ssh_host_mldsa44_ed25519_key\nHostKeyAlgorithms ssh-mldsa44-ed25519\nPermitRootLogin yes\nPasswordAuthentication yes\nPubkeyAuthentication yes\n' > /etc/ssh/sshd_config.d/00-hybrid.conf
EXPOSE 22
ENTRYPOINT ["/usr/sbin/sshd", "-D", "-e"]
