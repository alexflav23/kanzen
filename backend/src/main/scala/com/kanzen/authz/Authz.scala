package com.kanzen.authz

import com.kanzen.auth.Principal
import com.kanzen.tenant.Tenant
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.{ConnectionIO, Fragment}

import java.util.UUID

/** F02 — the single place endpoints turn a principal into an `Authorizer`; default-deny + field-level response
  * filtering (`Authorizer.filterReadable`) apply uniformly, scoped to the caller's tenant.
  */
object Authz {

  def tenantFilter(p: Principal, alias: String = ""): Fragment =
    Fragment.const(s"and ${if (alias.isEmpty) "" else alias + "."}tenant_id =") ++ fr"${p.tenantId}"

  /** Single-role authorizer scoped to `tenantId`. */
  def authorizer(role: String, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Authorizer] =
    PermissionRepo.rulesFor(role, tenantId).map(Authorizer(_))

  /** F02 v2 — the user's full **composed** authorizer in `tenantId`: effective roles (primary + multi-role + nested
    * team roles + parent inheritance) merged with permission-set grants.
    */
  def forUser(userId: UUID, primaryRole: String, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Authorizer] =
    for {
      roles <- PermissionRepo.effectiveRoleNames(userId, primaryRole, tenantId)
      ruleSets <- PermissionRepo.rulesForRolesGrouped(roles, tenantId)
      grants <- PermissionRepo.setGrantsForRoles(roles, tenantId)
    } yield Authorizer.compose(ruleSets, grants)

  def forPrincipal(p: Principal): ConnectionIO[Authorizer] =
    forUser(p.userId, p.role, p.tenantId)
}
