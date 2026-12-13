package binstaller.core

import binstaller.config.Diagnostics

import scala.util.control.NonFatal

private[core] object PortBoundary:

  def invoke[E, A](
      portName: String,
      valueLabel: String,
      onFailure: String => E
  )(call: => Either[E, A]): Either[E, A] =
    val raw =
      try call
      catch case NonFatal(error) => Left(onFailure(Diagnostics.describe(error)))
    raw match
      case null                          => Left(onFailure(s"$portName returned null"))
      case Left(error) if error == null  => Left(onFailure(s"$portName returned null error"))
      case Right(value) if value == null => Left(onFailure(s"$portName returned null $valueLabel"))
      case other                         => other

  def invokeOption[E, A](
      portName: String,
      optionLabel: String,
      valueLabel: String,
      onFailure: String => E
  )(call: => Either[E, Option[A]]): Either[E, Option[A]] =
    invoke(portName, optionLabel, onFailure)(call).flatMap:
      case Some(value) if value == null => Left(onFailure(s"$portName returned null $valueLabel"))
      case other                        => Right(other)

  def invokeUnit[E](
      portName: String,
      onFailure: String => E
  )(call: => Either[E, Unit]): Either[E, Unit] =
    invokeUnitWithThrown(portName, onFailure, error => onFailure(Diagnostics.describe(error)))(call)

  def invokeUnitWithThrown[E](
      portName: String,
      onFailure: String => E,
      onThrown: Throwable => E
  )(call: => Either[E, Unit]): Either[E, Unit] =
    val raw: Either[E, Any] =
      try call
      catch case NonFatal(error) => Left(onThrown(error))
    raw match
      case null                         => Left(onFailure(s"$portName returned null"))
      case Left(error) if error == null => Left(onFailure(s"$portName returned null error"))
      case Right(null)                  => Left(onFailure(s"$portName returned null result"))
      case Right(_)                     => Right(())
      case Left(failure)                => Left(failure)

  def normalizeOptionalProvenance(provenance: Option[UrlProvenance]): Option[UrlProvenance] =
    provenance match
      case Some(value) if isValidProvenance(value) => Some(value)
      case _                                       => None

  def isValidProvenance(provenance: UrlProvenance): Boolean = provenance != null &&
    provenance.initialUrl != null &&
    provenance.finalUrl != null &&
    provenance.redirects != null &&
    provenance.redirects.forall(hop => hop != null && hop.from != null && hop.to != null)

  def requireValidProvenance(provenance: UrlProvenance): Unit =
    if provenance == null then throw upickle.core.Abort("expected URL provenance, found null")
    PersistedJson.requireField(provenance.initialUrl, "initialUrl")
    PersistedJson.requireField(provenance.finalUrl, "finalUrl")
    PersistedJson.requireVectorElements(provenance.redirects, "redirects")
    provenance.redirects.foreach: hop =>
      PersistedJson.requireField(hop.from, "from")
      PersistedJson.requireField(hop.to, "to")
