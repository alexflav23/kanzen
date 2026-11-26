# NixOS module — runs the Kanzen backend on an EC2 host (CLAUDE.md: EC2 autoscaling + NixOS).
# #9: Pulls the exact immutable versioned release pinned in SSM `/kanzen/${env}/release-version`
#     (`kanzen-backend-<git-sha>.txz`), verifies its `.sha256` digest before unpacking, and keeps
#     `app.prev` on disk for instant host-level inspection/recovery alongside SSM rollback.
{ config, lib, pkgs, ... }:
let
  cfg = config.services.kanzen-backend;
in
{
  options.services.kanzen-backend = {
    enable = lib.mkEnableOption "the Kanzen backend service";
    env = lib.mkOption {
      type = lib.types.str;
      default = "staging";
      description = "Deployment env — the SSM/Secrets prefix and the S3 pkgs bucket suffix (kanzen-<env>-pkgs).";
    };
    region = lib.mkOption {
      type = lib.types.str;
      default = "eu-west-1";
      description = "AWS region for SSM / Secrets Manager / S3.";
    };
  };

  config = lib.mkIf cfg.enable {
    users.users.kanzen = {
      isSystemUser = true;
      group = "kanzen";
      home = "/var/lib/kanzen";
      createHome = true;
    };
    users.groups.kanzen = { };

    systemd.services.kanzen-backend = {
      description = "Kanzen backend (${cfg.env})";
      wantedBy = [ "multi-user.target" ];
      after = [ "network-online.target" ];
      wants = [ "network-online.target" ];
      path = [ pkgs.awscli2 pkgs.gnutar pkgs.xz pkgs.jre_headless pkgs.coreutils pkgs.gawk ];
      environment = { AWS_DEFAULT_REGION = cfg.region; };

      preStart = ''
        set -euo pipefail
        umask 077
        cd /var/lib/kanzen

        ssm() { aws ssm get-parameter --name "/kanzen/${cfg.env}/$1" --query 'Parameter.Value' --output text; }
        sec() { aws secretsmanager get-secret-value --secret-id "kanzen/${cfg.env}/$1" --query 'SecretString' --output text; }

        # 1) Read the pinned immutable release artifact from SSM (#9 — never lexical latest)
        artifact="$(ssm release-version)"
        test -n "$artifact"
        if [ "$artifact" = "bootstrap" ]; then
          echo "ERROR: /kanzen/${cfg.env}/release-version is still 'bootstrap'; publish a versioned release first." >&2
          exit 1
        fi

        aws s3 cp "s3://kanzen-${cfg.env}-pkgs/$artifact" "$artifact"
        aws s3 cp "s3://kanzen-${cfg.env}-pkgs/$artifact.sha256" "$artifact.sha256"
        sha256sum -c "$artifact.sha256"

        rm -rf app.next
        mkdir -p app.next
        tar -xJf "$artifact" -C app.next --strip-components=1
        if [ -d app ]; then
          rm -rf app.prev
          mv app app.prev
        fi
        mv app.next app
        rm -f "$artifact" "$artifact.sha256"

        # 2) Render 0600 systemd EnvironmentFile from SSM + Secrets Manager
        {
          echo "KANZEN_ENV=${cfg.env}"
          echo "PORT=8080"
          echo "ADMIN_PORT=9990"
          echo "METRICS_PORT=9464"
          echo "PUBLIC_BASE_URL=$(ssm public-base-url)"
          echo "CORS_ALLOWED_ORIGINS=$(ssm web-origin)"
          echo "COGNITO_ISSUER=$(ssm cognito/issuer)"
          echo "COGNITO_AUDIENCE=$(ssm cognito/audiences)"
          echo "COGNITO_JWKS_URI=$(ssm cognito/jwks-uri)"
          echo "S3_BUCKET=$(ssm s3/bucket)"
          echo "S3_REGION=$(ssm s3/region)"
          echo "DATABASE_URL=$(ssm db/url)"
          echo "DB_USER=$(ssm db/user)"
          echo "DB_PASSWORD=$(sec db-password)"
          echo "BLOB_SECRET=$(sec blob-secret)"
          # Prod/staging talks to real AWS S3 via EC2 instance IAM role (#7 DefaultCredentialsProvider)
          echo "S3_ENDPOINT="
          echo "S3_ACCESS_KEY="
          echo "S3_SECRET_KEY="
        } > env
        chmod 600 env
      '';

      serviceConfig = {
        User = "kanzen";
        Group = "kanzen";
        WorkingDirectory = "/var/lib/kanzen";
        EnvironmentFile = "/var/lib/kanzen/env";
        ExecStart = "/var/lib/kanzen/app/bin/kanzen-backend";
        Restart = "on-failure";
        RestartSec = 5;
        NoNewPrivileges = true;
        ProtectSystem = "strict";
        ProtectHome = true;
        PrivateTmp = true;
        ReadWritePaths = [ "/var/lib/kanzen" ];
      };
    };
  };
}
